(ns nido.platform.secrets
  "Named credentials — the Notion and Slack tokens, the Claude accounts' tokens, the GitHub token —
   kept for the clutch this process acts for: one file per service in its secrets directory,
   NIDO_SECRETS where it is set, else its home's secrets/.

   What protects them in nido's runtime is where that directory is, not its mode: it is the
   clutch's secrets volume (nido-<c>-secrets, at /nido/secrets), which only the core, intake, the
   dashboard and the cli mount (`nido.platform.runtime`). Every container of the clutch runs as the
   same user, so the 0700 directory and 0600 files written here keep out no container that mounts
   the volume; they keep out other users of a host. A Job or a session mounts no such volume and
   reads no credential from a file: the core hands it the ones it needs by env when it starts its
   container (`nido.platform.enclosure.container/credential-env`). Nothing in the runtime reads a
   host's Keychain; the host carries a credential in once, by value on stdin
   (`bb nido:runtime:secret:put`)."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.core :as core]))

(defn- env [k] (System/getenv k))

(defn- secrets-dir
  "The directory this process keeps its clutch's credentials in, or nil where it reaches none: in
   nido's runtime (NIDO_RUNTIME=1) only NIDO_SECRETS names one — never the home volume, which every
   container mounts."
  []
  (or (not-empty (env "NIDO_SECRETS"))
      (when-not (= "1" (env "NIDO_RUNTIME"))
        (str (fs/path (core/nido-root) "secrets")))))

(defn- secret-file [service] (some-> (secrets-dir) (fs/path service) str))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]}
  secret-path
  "The file credential `service` is kept in, where this process reaches the clutch's secrets — for
   a tool that reads a credential from a file (ssh's -i) — else nil. Whether the file exists is not
   asked."
  [service]
  (secret-file service))

(defn- trimmed [raw]
  (when raw (let [t (str/trim raw)] (when-not (str/blank? t) t))))

(def ^:private owner-only-dir  (fs/str->posix "rwx------"))
(def ^:private owner-only-file (fs/str->posix "rw-------"))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]}
  read-secret
  "The current clutch's credential stored under `service`, trimmed, or nil when none is stored or
   it is blank. Never another clutch's: each keeps its own under its home."
  [service]
  (let [f (secret-file service)]
    (trimmed (when (and f (fs/exists? f)) (slurp f)))))

(defn- changed-file
  "The file saying when credential `service` last changed: under the clutch's home, which every
   container of the clutch reads. It holds a time alone."
  [service]
  (str (fs/path (core/nido-root) "credential-changes" service)))

(defn- note-changed! [service]
  (let [f (changed-file service)]
    (fs/create-dirs (fs/parent f))
    (spit f (str (java.time.Instant/now)))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :int]]}
  changed-at
  "When the current clutch's credential `service` was last given another value or removed, in epoch
   milliseconds, read wherever the clutch's home is, whether or not this process reaches its
   secrets; nil where no change is recorded."
  [service]
  (try (.toEpochMilli (java.time.Instant/parse (str/trim (slurp (changed-file service))))) (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat :string :string] :map]}
  store-secret!
  "Store `value` as the current clutch's credential under `service`, replacing any value already
   there, and record when, where it is another value (`changed-at`). Answers {:exit :err}; a
   non-zero exit means nothing was stored."
  [service value]
  (try
    (let [dir (or (secrets-dir) (throw (ex-info "this process reaches no secrets of its clutch's (NIDO_SECRETS is unset)" {})))
          f   (secret-file service)
          tmp (str f ".tmp")
          new? (not= (trimmed value) (read-secret service))]
      ;; recorded before the value is there and again after: whoever reads the old value in between
      ;; has read it before the second, and a store that ends in between has recorded the first
      (when new? (note-changed! service))
      (when-not (fs/exists? dir)
        (fs/create-dirs dir {:posix-file-permissions owner-only-dir}))
      (fs/set-posix-file-permissions dir owner-only-dir)
      (fs/delete-if-exists tmp)
      (fs/create-file tmp {:posix-file-permissions owner-only-file})
      (spit tmp value)
      (fs/move tmp f {:replace-existing true :atomic-move true})
      (when new? (try (note-changed! service) (catch Exception _ nil)))
      {:exit 0 :err ""})
    (catch Exception e
      {:exit 1 :err (ex-message e)})))

(defn ^{:malli/schema [:=> [:cat :string] :map]}
  delete-secret!
  "Forget the current clutch's credential `service`: its file removed. Answers {:exit :err}; a
   non-zero exit means it could not be removed."
  [service]
  (try
    (if-let [f (secret-file service)]
      (do (when (fs/delete-if-exists f) (note-changed! service)) {:exit 0 :err ""})
      {:exit 1 :err "this process reaches no secrets of its clutch's (NIDO_SECRETS is unset)"})
    (catch Exception e {:exit 1 :err (ex-message e)})))
