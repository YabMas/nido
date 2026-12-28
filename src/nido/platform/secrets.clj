(ns nido.platform.secrets
  "Named credentials — the Notion and Slack tokens, the Claude accounts' tokens, the GitHub token —
   kept for the clutch this process acts for.

   On a host each is an owner-only file in the clutch's home, under secrets/. In nido's runtime they
   are on the clutch's secrets volume (nido-<c>-secrets, at /nido/secrets), which only the core,
   intake, the dashboard, the cli and what upgrades them mount (`nido.platform.runtime`), and there
   they belong to a user none of those runs as. Every container of the clutch runs as one user, and
   those that mount the volume also read and write what every Job writes, where a Job can leave a
   link: so none of nido's own processes can open a credential by any path. They ask `nido-keep`
   (resources/runtime/keep), a small program with that user's setuid bit, by name. What it cannot
   keep out is a program that runs in such a container and asks as nido does.

   A Job or a session mounts no such volume: the core hands it the ones it needs by env when it
   starts its container (`nido.platform.enclosure.container/credential-env`). Nothing in the runtime
   reads a host's Keychain; the host carries a credential in once, by value on stdin
   (`bb nido:runtime:secret:put`)."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.core :as core]
   [nido.platform.sealed :as sealed])
  (:import
   [java.nio.file Files NoSuchFileException OpenOption StandardOpenOption]))

(defn- env [k] (System/getenv k))

(defn- kept?
  "Whether this process asks `nido-keep`: one of the runtime's that mounts the secrets volume, which
   NIDO_SECRETS says."
  []
  (some? (not-empty (env "NIDO_SECRETS"))))

(defn- named!
  "`service`, where it is a name a credential can have, as `nido-keep` holds one to be
   (resources/runtime/keep/keep.c, `named`). Throws, :credential :refused, for any other, so nothing is
   looked up by it: one with a slash or `..` would lead to another clutch's credentials."
  [service]
  (if (re-matches #"[A-Za-z0-9_@+][A-Za-z0-9._@+-]{0,127}" (str service))
    service
    (throw (ex-info (str "credential " (pr-str service) " was refused: that is no name of a credential")
                    {:credential :refused :service service}))))

(defn- reaches?
  "Whether this process reaches its clutch's credentials: on a host, or as one that mounts the secrets volume."
  []
  (or (kept?) (not= "1" (env "NIDO_RUNTIME"))))

(defn- unreadable! [service why]
  (throw (ex-info (str "credential " service " could not be reached: " why) {:credential :unreadable :service service})))

(defn- secret-file
  "The file a host keeps credential `service` in; nil in nido's runtime, where a process that mounts
   no secrets volume reaches none — never the home's, which every container mounts. Throws where the
   directory is a link: it could lead to another clutch's."
  [service]
  (when-not (= "1" (env "NIDO_RUNTIME"))
    (let [dir (fs/path (core/nido-root) "secrets")]
      (when (fs/sym-link? dir) (unreadable! service (str dir " is a link")))
      (str (fs/path dir service)))))

(defn- file-text
  "What the host's file of credential `service` holds, or nil where there is none. Throws where one is
   there that cannot be read, and where a link or anything but a file lies there, also one put there as it
   is read (`sealed/read-text`, which opens no link). Whether it is there is asked first, so that a
   directory that may not be searched fails it: `fs/exists?` answers false for one."
  [service]
  (when-let [f (secret-file service)]
    (try
      (fs/read-attributes f "isRegularFile" {:nofollow-links true})
      (sealed/read-text f)
      (catch NoSuchFileException _ nil)
      (catch java.io.IOException e (unreadable! service (str e)))
      (catch clojure.lang.ExceptionInfo e (unreadable! service (ex-message e))))))

(defn- trimmed [raw]
  (when raw (let [t (str/trim raw)] (when-not (str/blank? t) t))))

(def ^:private owner-only-dir  (fs/str->posix "rwx------"))
(def ^:private owner-only-file (fs/str->posix "rw-------"))

(def ^:private keep-ms
  "How long `nido-keep` is given: more than the 30 s it waits for the store before."
  45000)

(defn- run-keep
  "Run `nido-keep` with `args`, and `in` on its stdin where given, as `nido.platform.launch/call!`
   answers. The launcher reads the name commits are made under here, so it is resolved, not required."
  [args in]
  ((requiring-resolve 'nido.platform.launch/call!)
   (into ["/usr/local/bin/nido-keep"] args) (cond-> {:timeout-ms keep-ms} in (assoc :in in))))

(defn- ask!
  "What `nido-keep` prints for `args` about credential `service`, or nil where there is none of that
   name. Throws where it refuses what was asked (:credential :refused) and where the credential could
   not be read or written (:credential :unreadable), each with why."
  [service args in]
  (let [{:keys [exit out err message timed-out]} (run-keep args in)
        no! (fn [kind why] (throw (ex-info (str "credential " service " " why) {:credential kind :service service})))
        said (or (trimmed err) message (str "nido-keep exited " exit))]
    (cond
      timed-out  (no! :unreadable (str "could not be reached: nido-keep did not end within " keep-ms " ms"))
      (= 0 exit) out
      (= 3 exit) nil
      (= 4 exit) (no! :refused (str "was refused: " said))
      :else      (no! :unreadable (str "could not be reached: " said)))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]}
  read-secret
  "The current clutch's credential stored under `service`, trimmed, or nil when none is stored, it is
   blank, or this process reaches none. Never another clutch's. Throws where there may be one and it
   could not be read, or the name is none a credential can have (`named!`): that is not the same as
   having none, and says why."
  [service]
  (named! service)
  (trimmed (if (kept?)
             (ask! service ["get" service] nil)
             (file-text service))))

(defn- changes-dir [] (fs/path (core/nido-root) "credential-changes"))

(defn- changed-file
  "The file saying when credential `service` last changed: under the clutch's home, which every
   container of the clutch reads. It holds a time alone."
  [service]
  (str (fs/path (changes-dir) service)))

(defn- note-changed!
  "Record that `service` changes now. Every container of the clutch writes where the record lies, so
   nothing there is followed: a link in the record's place is replaced, by a file made beside it and
   moved over it, and one in its directory's is refused. Throws where it is not recorded."
  [service]
  (let [dir (changes-dir)
        tmp (fs/path dir (str "." service "." (random-uuid)))]
    (when-not (fs/exists? dir {:nofollow-links true}) (fs/create-dirs dir))
    (when-not (fs/directory? dir {:nofollow-links true})
      (throw (ex-info (str dir " is " (if (fs/sym-link? dir) "a link" "no directory")
                           ", so when the credential changes cannot be recorded: remove it and store again") {})))
    (try
      (Files/write tmp (.getBytes (str (java.time.Instant/now)))
                   ^"[Ljava.nio.file.OpenOption;"
                   (into-array OpenOption [StandardOpenOption/CREATE_NEW StandardOpenOption/WRITE]))
      (fs/move tmp (changed-file service) {:replace-existing true :atomic-move true})
      (finally (fs/delete-if-exists tmp)))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :int]]}
  changed-at
  "When the current clutch's credential `service` was last given another value or removed, in epoch
   milliseconds, read wherever the clutch's home is, whether or not this process reaches its
   secrets; nil where no change is recorded, or what lies there is no file: a Job writes there too, and a
   pipe would hold up whoever reads it. Throws for a name no credential can have (`named!`)."
  [service]
  (named! service)
  (try (.toEpochMilli (java.time.Instant/parse (str/trim (sealed/read-text (changed-file service))))) (catch Exception _ nil)))

(def ^:private store-monitor (Object.))

(def ^:private unreached {:exit 1 :err "this process reaches no secrets of its clutch's (NIDO_SECRETS is unset)"})

(defn- put!
  "Make `value` the credential `service`, whole or not at all."
  [service value]
  (if (kept?)
    ;; its length is told, so a value cut short by this process's end is not stored
    (ask! service ["put" service (str (alength (.getBytes (str value) "UTF-8")))] (str value))
    (let [f   (secret-file service)
          dir (fs/parent f)
          tmp (str f ".tmp")]
      (when-not (fs/exists? dir) (fs/create-dirs dir {:posix-file-permissions owner-only-dir}))
      (fs/set-posix-file-permissions dir owner-only-dir)
      (fs/delete-if-exists tmp)
      (fs/create-file tmp {:posix-file-permissions owner-only-file})
      (spit tmp value)
      (fs/move tmp f {:replace-existing true :atomic-move true}))))

(defn ^{:malli/schema [:=> [:cat :string :string] :map]}
  store-secret!
  "Store `value` as the current clutch's credential under `service`, replacing any value already
   there, and record when, where it is another value (`changed-at`). Answers {:exit :err}; a non-zero
   exit means it was not stored, and why."
  [service value]
  (if-not (reaches?)
    unreached
    (try
      (named! service)
      (locking store-monitor
        ;; one that cannot be read is replaced all the same, as another value
        (let [new? (not= (trimmed value) (try (read-secret service) (catch Exception _ ::unread)))]
          ;; recorded before the value is there and again after: whoever reads the old value in between
          ;; has read it before the second, and a store that ends in between has recorded the first
          (when new? (note-changed! service))
          (put! service value)
          (when new? (try (note-changed! service) (catch Exception _ nil)))))
      {:exit 0 :err ""}
      (catch Exception e {:exit 1 :err (or (ex-message e) (str e))}))))

(defn ^{:malli/schema [:=> [:cat :string] :map]}
  delete-secret!
  "Forget the current clutch's credential `service`, and record when (`changed-at`). Answers
   {:exit :err}, 0 where there was none; a non-zero exit means it was not removed, and why."
  [service]
  (if-not (reaches?)
    unreached
    (try
      (named! service)
      (locking store-monitor
        ;; recorded before and again after, as a store is
        (note-changed! service)
        (if (kept?) (ask! service ["forget" service] nil) (fs/delete-if-exists (secret-file service)))
        (try (note-changed! service) (catch Exception _ nil)))
      {:exit 0 :err ""}
      (catch Exception e {:exit 1 :err (or (ex-message e) (str e))}))))
