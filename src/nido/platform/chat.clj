(ns nido.platform.chat
  "A dashboard chat's agent, in a container of its own: what the core starts for one, what it is
   told apart by, and when it is gone.

   The dashboard's container mounts the clutch's secrets and its control volume, so no agent runs in
   it. The dashboard asks the core, on the control socket alone, for a chat's agent (`ask!`, runtime
   verb :chat), saying which chat, its role, its directory and its session; the core checks each
   (`refusal`), and builds the argv itself: the request carries no command, image, mount or
   variable. The container works as a Job's does (`container/work-mounts`) — the machine, code,
   cache and claude volumes, the clutch's signer, a token of its own for core.sock — and has neither
   the secrets, nor the control volume, nor a gate. A person waits on it, so it ranks as a session
   (`oom-score`, `cgroup-parent`).

   Its program is the relay (`nido.platform.chat-relay`), which the dashboard reaches by the
   container's name with a key the core made for that container alone: handed to it by name, never in
   an argv, and answered to the dashboard over the control socket. It is written nowhere by nido;
   the runtime keeps it with the container's environment, as it keeps every token, where only a
   holder of the runtime's API reads it back — which is how the core answers it again to a dashboard
   that replaced the one that asked first.

   What the core lets the container ask is read off the labels the core gave it, nido.role=chat and
   nido.chat.role, of a container that also has the name the core gives a chat's: no caller of a
   gate creates one so labelled or so named (`nido.platform.docker-gate/reserved-name`,
   `role-labels`), and a step of a build, whose labels are its Dockerfile's to say, is named by the
   runtime and so is nobody (`container/asker-of`). `operator?` alone widens anything.

   HIDES the container's name, its labels, argv and key, and how it is found again. Every runtime
   command is made through the bounded call its caller hands it."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [nido.platform.docker-gate :as gate]
            [nido.platform.enclosure.container :as container]
            [nido.platform.host :as host]
            [nido.platform.vcs-guard :as vcs-guard])
  (:import [java.nio.file Files LinkOption Paths]))

(def relay-port
  "The port a chat's relay listens on in its container, on the clutch's network."
  7341)

(def key-var
  "The variable the relay reads its container's key from. The agent it starts is not given it."
  "NIDO_CHAT_KEY")

(def ^:private roles
  "The roles a chat has, and whether its agent works in a session's worktree: the operator in the
   clutch's operator directory, an explorer in the copy of a project's main made for it, the UI
   specialist and the catalog's design chat each in its session."
  {:operator false :explorer false :ui true :design true})

(def ^:private memory
  "The most memory a chat's container may take: an agent and what its tools run."
  (* 8 1024 1024 1024))

(def ^:private oom-score
  "The kernel's out-of-memory rank of a chat's container, a session's: after every Job."
  200)

(def ^:private cgroup-parent
  "The cgroup a chat's container is placed under, the sessions'."
  "nido-sessions.slice")

(def ^:private call-ms 30000)
(def ^:private start-ms 120000)

(defn- hash-of [s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes (str s) "UTF-8"))]
    (subs (apply str (map #(format "%02x" %) d)) 0 16)))

(defn ^{:malli/schema [:=> [:cat :string :string] :string]}
  container-name
  "The name of clutch `clutch`'s container for the agent of chat `chat` (its id, any text): one a
   gate lets the core alone give (`nido.platform.docker-gate/reserved-name`). Pure."
  [clutch chat]
  (str "nido-" clutch "-chat-" (hash-of chat)))

(defn- wait-file
  "Where the relay of container `n` marks, on the machine volume, that its agent waits for memory."
  [home n]
  (str home "/runtime/chats/" n "/wait"))

(defn- new-key []
  (let [b (byte-array 32)]
    (.nextBytes (java.security.SecureRandom.) b)
    (apply str (map #(format "%02x" %) b))))

;; ── who may be started where ─────────────────────────────────────────────────

(defn- real
  "Directory `path` with every symlink of it followed, or nil where it is no directory."
  [path]
  (try (let [p (.toRealPath (Paths/get (str path) (make-array String 0)) (make-array LinkOption 0))]
         (when (Files/isDirectory p (make-array LinkOption 0)) (str p)))
       (catch Exception _ nil)))

(defn- below? [root path]
  (boolean (and root path (str/starts-with? (str path) (str root "/")))))

(defn- worktrees-of
  "The directories the containers of session `session` (\"<project>/<session>\") of clutch `clutch`
   were started in, as the runtime answers them: its worktree; nil where it did not answer."
  [call cli clutch session]
  (let [ls (call [cli "ps" "-a" "--filter" (str "label=nido.clutch=" clutch) "--filter" "label=nido.role=session"
                  "--filter" (str "label=nido.session=" session) "--format" "{{.Names}}"] {:timeout-ms call-ms})
        ns (filter #(gate/fits-name? clutch % {"nido.clutch" clutch "nido.role" "session" "nido.session" session})
                   (map str/trim (str/split-lines (str (:out ls)))))]
    (when (= 0 (:exit ls))
      (if (empty? ns)
        #{}
        (let [r (call (into [cli "inspect" "--type" "container" "-f" "{{.Config.WorkingDir}}"] ns) {:timeout-ms call-ms})]
          (when (= 0 (:exit r)) (set (remove str/blank? (map str/trim (str/split-lines (str (:out r))))))))))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:maybe :string]]}
  refusal
  "Why request `req` ({:chat :role :dir :session}) is not one the core starts an agent for, or nil:
   a chat with an id of one line; a role of `roles`; a session (\"<project>/<session>\") exactly
   where the role has one; and a directory that is there, named with no symlink in it — what it
   resolves to is itself — and is the role's: a session's own worktree, as the runtime says the
   session's container works in it (`:worktrees`, a set, nil where that could not be read), on the
   clutch's code; else the clutch's operator directory, or the tree of a copy under its snapshots.
   `where` is {:home :code :worktrees}."
  [{:keys [home code worktrees]} {:keys [chat role dir session]}]
  (let [line? #(and (string? %) (re-matches #"[^\n\r\x00]{1,300}" %))
        in-session? (get roles role)
        r     (when (line? dir) (real dir))
        home* (real home)
        code* (real code)]
    (cond
      (not (line? chat)) "the request names no chat"
      (nil? in-session?) (str "no chat has role " (pr-str role))
      (not (line? dir)) "the request names no directory"
      (nil? r) (str dir " is no directory")
      ;; the root itself may be reached by a link (a Mac's /tmp); nothing below it is
      (not (some (fn [[root root*]] (and root* (below? root dir) (= r (str root* (subs dir (count (str root)))))))
                 [[home home*] [code code*]]))
      (str dir " is not under the clutch's code or its home, or is reached through a link")
      (and in-session? (not (and (line? session) (re-matches #"[^/]+/[^/]+" session))))
      (str "a " (name role) " chat names its session, as <project>/<session>")
      (and (not in-session?) (some? session)) (str "a " (name role) " chat is of no session")
      (and in-session? (nil? worktrees)) (str "the runtime did not say where session " session " works")
      (and in-session? (not (and (below? code dir) (contains? worktrees dir))))
      (str dir " is not session " session "'s worktree")
      (and (= :operator role) (not= dir (str home "/operator")))
      (str dir " is not the clutch's operator directory")
      (and (= :explorer role)
           (not (re-matches (re-pattern (str (java.util.regex.Pattern/quote (str home)) "/snapshots/[^/]+/[^/]+/tree")) dir)))
      (str dir " is no copy made for an explorer"))))

;; ── the container ────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :map :map] [:vector :string]]}
  run-argv
  "The runtime argv that starts the agent's container of request `req` ({:chat :role :dir :session})
   under `s` ({:cli :clutch :user :volumes :image :release :env :names :token-args}): detached, kept
   once it ends, never restarted, on the clutch's network alone, labelled the clutch's with the
   chat's role — and its session, whose down ends it by that label; capped and ranked
   (`memory`, `oom-score`); `:env` by value and `:names` by name alone, the relay's key among them;
   working in the chat's directory, running the relay out of the release. Pure."
  [{:keys [cli clutch user volumes image source env names token-args]} {:keys [chat role dir session]}]
  (let [n (container-name clutch chat)]
    (-> [cli "run" "-d" "--init" "--name" n "--hostname" n "--restart" "no" "--cap-drop" "NET_RAW"
         ;; no program gives it another user: CI's root can leave a setuid one on the code volume
         "--security-opt" "no-new-privileges"
         "--network" (str "nido-" clutch)
         "--label" (str "nido.clutch=" clutch) "--label" "nido.role=chat"
         "--label" (str "nido.chat.role=" (name role))]
        (into (when session ["--label" (str "nido.session=" session)]))
        (into token-args)
        (into (when user ["-u" user]))
        (into (container/work-mounts user volumes))
        (into (vcs-guard/signer-mount clutch))
        (into host/runtime-cgroup-mount)
        (into (mapcat (fn [[k v]] ["-e" (str k "=" v)])) (sort (merge env vcs-guard/signing-env {"HOME" "/nido/user"})))
        (into (mapcat (fn [k] ["-e" k])) (sort (conj (set names) key-var)))
        (into ["--memory" (str memory) "--memory-swap" (str memory)
               "--oom-score-adj" (str oom-score) "--cgroup-parent" cgroup-parent
               "-w" dir image
               "bb" "--config" (str source "/bb.edn") "nido:chat:relay" ":port" (str relay-port)]))))

(defn- standing
  "The container `n` as the runtime holds it — {:running? :key :works-as}, the last the role, session
   and directory it was started with — nil where it holds none, or
   {:why …} where it did not answer or holds one that is no chat's of `clutch`."
  [call cli clutch n]
  (let [r (call [cli "inspect" "--type" "container" "-f"
                 "{{json .State.Running}}\t{{json .Config.Labels}}\t{{json .Config.WorkingDir}}\t{{json .Config.Env}}" n] {:timeout-ms call-ms})]
    (cond
      (= 0 (:exit r))
      (let [[run labels dir env] (map #(try (json/parse-string %) (catch Exception _ nil))
                                      (str/split (str/trim (str (:out r))) #"\t" 4))]
        (if (and (= "chat" (get labels "nido.role")) (= clutch (get labels "nido.clutch")))
          {:running? (true? run)
           :works-as {:role (get labels "nido.chat.role") :session (get labels "nido.session") :dir dir}
           :key (some #(when (str/starts-with? (str %) (str key-var "=")) (subs % (inc (count key-var)))) env)}
          {:why (str "container " n " is no chat's of this clutch")}))
      (re-find #"(?i)no such (container|object)" (str (:err r))) nil
      :else {:why (str "the runtime did not answer for container " n)})))

(defn ^{:malli/schema [:=> [:cat fn? :string :string :string] [:maybe :string]]}
  end!
  "End and remove clutch `clutch`'s container for the agent of chat `chat`, whether or not one runs,
   through the bounded call `call`: nil, or why not."
  [call cli clutch chat]
  (let [n (container-name clutch chat)
        {:keys [why] :as s} (standing call cli clutch n)]
    (cond why why
          (nil? s) nil
          :else (let [r (call [cli "rm" "-f" n] {:timeout-ms start-ms})]
                  (when-not (or (= 0 (:exit r)) (re-find #"(?i)no such container" (str (:err r))))
                    (str "container " n " was not removed: " (str/trim (str (:err r) (:message r)))))))))

(defn- created-at
  "When a container `ps` says was created at `s` (\"2026-12-25 10:00:00 +0100 CET\") was, in epoch ms,
   or nil."
  [s]
  (try (.toEpochMilli (.toInstant (java.time.ZonedDateTime/parse
                                   (str/replace (str/trim (str s)) #"^(\S+ \S+ \S+).*$" "$1")
                                   (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss Z"))))
       (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat fn? :string :string [:? [:maybe :string]]]
                       [:map {:closed true} [:gone :int] [:why {:optional true} :string]]]}
  sweep!
  "Remove the chat containers of clutch `clutch` that have ended, or were made longer ago than a start
   may take and never started — a session's alone, whether or not they have, where `session`
   (\"<project>/<session>\") is given, as its down does. Answers how many went, and :why where the
   runtime did not say which there are or did not remove one: never read as there being none."
  [call cli clutch & [session]]
  (let [said (fn [r] (str/trim (str (:err r) (:message r) (when (:timed-out r) " it did not end within its deadline"))))
        ls (call (-> [cli "ps" "-a" "--filter" (str "label=nido.clutch=" clutch) "--filter" "label=nido.role=chat"]
                     (into (if session
                             ["--filter" (str "label=nido.session=" session)]
                             ["--filter" "status=exited" "--filter" "status=dead" "--filter" "status=created"]))
                     (into ["--format" "{{.Names}}|{{.State}}|{{.CreatedAt}}"]))
                 {:timeout-ms call-ms})]
    (if (not= 0 (:exit ls))
      {:gone 0 :why (str "the runtime did not say which chats' containers there are: " (said ls))}
      (let [old? #(let [t (created-at %)] (and t (< t (- (System/currentTimeMillis) start-ms))))
            ns (for [l (str/split-lines (str (:out ls)))
                     :let [[n state created] (str/split (str/trim l) #"\|" 3)]
                     :when (and (not (str/blank? n)) (or session (not= "created" state) (old? created)))]
                 n)
            left (keep (fn [n] (let [r (call [cli "rm" "-f" n] {:timeout-ms start-ms})]
                                 (when-not (or (= 0 (:exit r)) (re-find #"(?i)no such container" (str (:err r))))
                                   (str "container " n " was not removed: " (said r)))))
                       ns)]
        (cond-> {:gone (- (count ns) (count left))}
          (seq left) (assoc :why (str/join "; " left)))))))

(defn ^{:malli/schema [:=> [:cat fn? :map :map] :map]}
  ask!
  "The core's answer to a dashboard's request `req` ({:chat :role :dir :session :renew? :end?}) for a
   chat's agent, under `s` ({:cli :clutch :home :code :user :volumes :image :source}) through the bounded
   call `call`: {:host :port :key :wait :running?} — where its relay is reached, with what key, the
   file that is there while its agent waits for memory, and whether it ran already — or {:refused
   why}. One that runs is answered as it is, whatever release it runs, since a turn may be running
   in it. `:renew?`, for an asker that found none, ends it and starts another as this one was started,
   with the credentials and image of now: one that names another role, session or directory than the
   one that runs, or that would be refused if none ran, is refused, and the one that runs is left.
   `:end?` ends it and answers {:ended true}. The credentials are the ones a session is handed
   (`container/session-credentials`), read now, by name."
  [call {:keys [cli clutch home code] :as s} {:keys [chat role dir session renew? end?] :as req}]
  (let [n   (container-name clutch (str chat))
        at  (fn [k running?] {:host n :port relay-port :key k :wait (wait-file home n) :running? running?})
        ended (when end? (end! call cli clutch (str chat)))
        now (when-not end? (standing call cli clutch n))
        runs? (and (:running? now) (:key now))]
    (cond
      ended {:refused ended}
      end? {:ended true}
      (:why now) {:refused (:why now)}
      (and runs? (not renew?)) (at (:key now) true)
      :else
      (if-let [why (or (refusal {:home home :code code
                                 :worktrees (when (string? session) (worktrees-of call cli clutch session))}
                                {:chat chat :role role :dir dir :session session})
                       (when (and runs? (not= (:works-as now) {:role (name role) :session session :dir dir}))
                         (str "chat " chat "'s agent runs with another role, session or directory and is left"))
                       ;; the one that is renewed, or one of its name that runs no more or never did
                       (when now (end! call cli clutch (str chat))))]
        {:refused why}
        (do
          ;; whatever other chat's has ended
          (sweep! call cli clutch)
          (let [k     (new-key)
                token (container/asker-args)
                read  (fn [f] (try (f) (catch Exception e {::unread (or (ex-message e) (str (class e)))})))
                creds (read container/session-credentials)
                image (read #(or (container/image-for dir) (:image s)))
                wait  (wait-file home n)
                r     (cond
                        (::unread creds) {:message (str "its credentials could not be read: " (::unread creds))}
                        (::unread image) {:message (::unread image)}
                        :else
                        (call (run-argv (assoc s :names (keys creds) :token-args (:argv token)
                                                 :image image
                                                 :env (merge (:env s) {"NIDO_ADMISSION_WAIT_FILE" wait}))
                                          req)
                                {:timeout-ms start-ms :env (merge creds (:env token) {key-var k})}))]
            (if (= 0 (:exit r))
              (at k false)
              {:refused (str "the chat's container did not start: " (str/trim (str (:err r) (:message r))))})))))))

(defn ^{:malli/schema [:=> [:cat [:maybe [:map-of :string :string]]] :boolean]}
  operator?
  "Whether the container labelled `labels` is the one the core started for the operator's chat: what
   may run session verbs on any session of its clutch. Read off what the core recorded about it as it
   started it, never off anything it sends. Pure."
  [labels]
  (and (= "chat" (get labels "nido.role")) (= "operator" (get labels "nido.chat.role"))))
