(ns nido.coordinator.source.queue
  "The envelope queue: every arrival the intake host dispatches waits here, as one file.

   An envelope has an identity, stamped as its :id when it is queued — a broadcast's event id, a
   direct-target envelope's key when its caller names one, else a fresh id the queue gives it.
   A KEYED envelope (every broadcast, and a direct-target one queued under a key) is admitted once
   per key: the key stays taken while the envelope waits, while it is claimed and after it is
   retired, so a second admission of it answers :duplicate however long apart the two arrive.

   An envelope moves pending → claimed → retired. `drain!` claims what is pending; the host
   dispatches each and `retire!`s it only once its dispatch returned, so every envelope claimed and
   not retired (`claimed`) — one whose dispatch threw, or one a stopped host left — is taken back by
   the host's next dispatch pass and dispatched again in whole. A retired keyed envelope is
   kept under fired-keys, which is what keeps its key taken; an unkeyed one is deleted. How often a
   claimed envelope's dispatch threw, and the last refusal, are kept beside its claim until it
   retires (`dispatch-threw!`, `refused`), for intake status to list.

   A file in the queue that does not read as an envelope, and an event deliver! refused as
   malformed, are moved to the quarantine for a person to read — never dispatched, never lost."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.record.state :as cstate]
   [nido.platform.io :as io]))

(defn- claimed-dir [] (str (fs/path (cstate/coordinator-root) "claimed")))

(defn- threw-dir
  "Where a claimed envelope's thrown dispatches are kept until it retires — one file per claim,
   named by the claim's file name."
  []
  (str (fs/path (cstate/coordinator-root) "threw")))

(defn- threw-file [claim] (fs/path (threw-dir) (str (fs/file-name claim))))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  quarantine-dir
  "Where a malformed envelope file or a rejected event is kept for a person to read."
  []
  (str (fs/path (cstate/coordinator-root) "quarantine")))

(defn- read-envelope-file [path]
  (try
    (let [v (edn/read-string (slurp (str path)))]
      (if (map? v)
        [v nil]
        [nil (ex-info "envelope is not a map" {:value v})]))
    (catch Exception e [nil e])))

(def ^:private keyed-prefix
  "A keyed envelope's file is `keyed-<key>.edn` while it waits or is claimed, so the name alone
   says the key is taken."
  "keyed-")

(defn- keys-lock []
  (io/lock-path-for (str (fs/path (cstate/fired-keys-dir) "keys"))))

(defn- keyed? [f] (str/starts-with? (str (fs/file-name f)) keyed-prefix))

(defn- key-of [f]
  (let [n (str (fs/file-name f))]
    (subs n (count keyed-prefix) (- (count n) (count ".edn")))))

(defn- warn [& parts]
  (binding [*out* *err*] (println (apply str "WARN: queue — " parts))))

(defn- stamp [envelope id]
  (let [now (clock/now-iso)]
    (-> envelope
        (assoc :received-at now)
        (cond->
          (not (contains? envelope :id))         (assoc :id id)
          (not (contains? envelope :created-at)) (assoc :created-at now)
          (not (contains? envelope :priority))   (assoc :priority 0)))))

(defn- ensure-dirs! []
  (doseq [d [(cstate/queue-dir) (cstate/fired-keys-dir) (claimed-dir)]] (fs/create-dirs d)))

(defn- taken? [key]
  (or (fs/exists? (fs/path (cstate/fired-keys-dir) (str key ".edn")))
      (fs/exists? (fs/path (claimed-dir) (str keyed-prefix key ".edn")))))

(defn ^{:malli/schema [:=> [:cat :string :Envelope] [:enum :delivered :duplicate :failed]]}
  admit!
  "Queue `envelope` under `key` unless the key is taken — by an envelope waiting, claimed, or
   retired. Answers :delivered once the envelope is durable, :duplicate when the key was taken
   (writing nothing), :failed when nothing durable was written. Never throws.

   Queueing and taking the key are ONE write: the envelope is written whole to a temp file and
   then hard-linked to its keyed name, which fails when the name exists. So no stop leaves a key
   taken with no envelope, or an envelope with its key free. `key` must be a plain file name —
   letters, digits, `.`, `_` and `-`."
  [key envelope]
  (if-not (re-matches #"[A-Za-z0-9._-]+" (str key))
    (do (warn "refusing a key that is not a plain file name: " (pr-str key)) :failed)
    (try
      (ensure-dirs!)
      (let [path (fs/path (cstate/queue-dir) (str keyed-prefix key ".edn"))
            tmp  (fs/path (cstate/queue-dir) (str "." key "." (random-uuid) ".tmp"))]
        (io/with-file-lock (keys-lock)
          (fn []
            (if (taken? key)
              :duplicate
              (try
                (spit (str tmp) (str (pr-str (stamp envelope key)) "\n"))
                (java.nio.file.Files/createLink (fs/path path) (fs/path tmp))
                :delivered
                (catch java.nio.file.FileAlreadyExistsException _ :duplicate)
                (finally (try (fs/delete-if-exists tmp) (catch Exception _ nil))))))))
      (catch Exception e
        (warn "admitting " key " failed — " (ex-message e))
        :failed))))

(defn ^{:malli/schema [:=> [:cat :string :Envelope] :map]}
  enqueue-keyed!
  "Queue a direct-target `envelope` under `key` unless the key is taken (`admit!`); its identity
   is the key. Returns `{:queued path}` or `{:already-queued key}`; throws when it could not be
   written."
  [key envelope]
  (when-not (re-matches #"[A-Za-z0-9._-]+" (str key))
    (throw (ex-info "an envelope key must be a plain file name" {:key key})))
  (case (admit! key envelope)
    :delivered {:queued (str (fs/path (cstate/queue-dir) (str keyed-prefix key ".edn")))}
    :duplicate {:already-queued key}
    (throw (ex-info "the envelope could not be queued" {:key key}))))

(defn ^{:malli/schema [:=> [:cat :Envelope] :any]}
  enqueue!
  "Write an envelope to the queue under an id the queue gives it, which is its identity. Stamps
   :created-at (when the caller produced it), :received-at (when we observed it), and defaults
   :priority to 0. Returns its path."
  [envelope]
  (let [id   (str (random-uuid))
        path (str (fs/path (cstate/queue-dir) (str id ".edn")))]
    (ensure-dirs!)
    (io/with-file-lock (keys-lock) (fn [] (io/write-edn! path (stamp envelope id))))
    path))

(defn ^{:malli/schema [:=> [:cat :any :any] :Path]}
  quarantine!
  "Keep `value` (a refused event, or a file's text) in the quarantine with why it was refused.
   Returns the path it was written to; throws when it could not be."
  [value why]
  (fs/create-dirs (quarantine-dir))
  (let [path (str (fs/path (quarantine-dir) (str (random-uuid) ".edn")))]
    (io/write-edn! path {:refused-at (clock/now-iso) :why why :value value})
    path))

(defn- quarantine-file! [f err]
  (fs/create-dirs (quarantine-dir))
  (warn "malformed queue file " f " — " (ex-message err))
  (fs/move f (fs/path (quarantine-dir) (str (fs/file-name f) ".malformed")) {:replace-existing true}))

(defn- tagged-payload
  "The payload of a broadcast a source emitted before events were tagged by :kind and deliver!
   admitted them (its envelope carries no :id), in the variant its source's Event union now
   gives the same change — the base revision's broadcast shapes, one per source type it ran.
   Only these types were ever broadcast untagged: every other type was admitted by deliver!."
  [{:keys [type payload]}]
  (case type
    :drain             (-> payload (dissoc :what) (assoc :kind (some-> (:what payload) name)))
    :improvement       (-> payload (dissoc :kind)
                           (cond-> (:kind payload) (assoc :proposal-kind (:kind payload)))
                           (assoc :kind "proposal"))
    :improvement-sweep (assoc payload :kind (:leg payload))
    :session-failure   (assoc payload :kind "start-failures")
    :slack-channel     (assoc payload :kind "message")
    :slack-events      (assoc payload :kind "thread-owled")
    :notion-view       (assoc payload :kind "page-entered")
    payload))

(defn- with-identity
  "`envelope`, read back from file `f`, with its identity: the :id it was stamped with, or — one
   queued before envelopes were stamped — what the queue already holds of it: its broadcast's
   event id, else its key (`keyed-<key>.edn`), else its file's name, which its claim keeps. A
   broadcast queued before deliver! admitted events (no :id) has its payload read back in
   the shape its source's Event union now gives it (`tagged-payload`) — the one place that shape
   is translated, so nothing after the queue reads a pre-upgrade payload."
  [f envelope]
  (let [envelope (if (and (:broadcast envelope) (not (contains? envelope :id)))
                   (assoc-in envelope [:broadcast :payload] (tagged-payload (:broadcast envelope)))
                   envelope)]
    (if (contains? envelope :id)
      envelope
      (assoc envelope :id (or (get-in envelope [:broadcast :event-id])
                              (if (keyed? f)
                                (key-of f)
                                (let [n (str (fs/file-name f))] (subs n 0 (- (count n) (count ".edn"))))))))))

(defn- read-claims
  "Read each claimed file `fs`, quarantining what does not read — the file is read back as
   admit! wrote it, and no event in it is checked against a schema again; each envelope carries the
   path of its claim as :queue/claim. Listed by when each was received, then its claim, which is
   a convenience to a reader: the queue keeps no admission position, and no dispatch relies on
   the order."
  [files]
  (->> (reduce (fn [acc f]
                 (let [[envelope err] (read-envelope-file f)]
                   (if err
                     (do (quarantine-file! f err) acc)
                     (conj acc (assoc (with-identity f envelope) :queue/claim (str f))))))
               [] files)
       (sort-by (juxt #(str (:received-at %)) :queue/claim))
       vec))

(defn- envelope-files [dir]
  (if (fs/exists? dir)
    (->> (fs/list-dir dir)
         (filter #(re-matches #"[^.].*\.edn$" (str (fs/file-name %))))
         (sort-by str))
    []))

(defn ^{:malli/schema [:=> [:cat] [:vector :Envelope]]}
  drain!
  "Claim every pending envelope and return them, each carrying its claim as :queue/claim. A
   claimed envelope stays claimed — its key still taken — until `retire!`. It reads back what
   admit! wrote and checks no event against a schema again; a file that does not read at all is
   quarantined."
  []
  (ensure-dirs!)
  (let [moved (io/with-file-lock (keys-lock)
                (fn []
                  (mapv (fn [f]
                          (let [dest (fs/path (claimed-dir) (fs/file-name f))]
                            (fs/move f dest {:atomic-move true :replace-existing true})
                            dest))
                        (envelope-files (cstate/queue-dir)))))]
    (read-claims moved)))

(defn ^{:malli/schema [:=> [:cat] [:vector :Envelope]]}
  claimed
  "The envelopes claimed and not retired, by this host or one before it — taken back by every
   dispatch pass, in no order promised."
  []
  (read-claims (envelope-files (claimed-dir))))

(defn ^{:malli/schema [:=> [:cat :map :string] :any]}
  dispatch-threw!
  "Record that claimed `envelope`'s dispatch threw, with `refusal` and when, durably beside its
   claim — counted once per call. Kept until the envelope retires, for intake status to list
   (`refused`). An envelope with no claim is left alone."
  [envelope refusal]
  (when-let [claim (:queue/claim envelope)]
    (let [f    (threw-file claim)
          prev (when (fs/exists? f) (first (read-envelope-file f)))]
      (fs/create-dirs (threw-dir))
      (io/write-edn! (str f) {:id      (:id envelope)
                              :claim   claim
                              :count   (inc (or (:count prev) 0))
                              :refusal refusal
                              :at      (clock/now-iso)}))))

(defn ^{:malli/schema [:=> [:cat] [:vector [:map [:envelope :Envelope] [:count :int] [:refusal :string] [:at :string]]]]}
  refused
  "Each claimed envelope whose dispatch has thrown: {:envelope :count :refusal :at} — how often,
   the last refusal and when. Reads the queue's directories alone, so it answers whether or not
   the intake host runs. A record whose claim has gone is not listed."
  []
  (->> (envelope-files (threw-dir))
       (keep (fn [f]
               (let [[r _] (read-envelope-file f)]
                 (when (and r (:claim r) (fs/exists? (:claim r)))
                   (let [[env _] (read-envelope-file (:claim r))]
                     (when env
                       {:envelope (assoc (with-identity (:claim r) env) :queue/claim (:claim r))
                        :count    (:count r)
                        :refusal  (:refusal r)
                        :at       (:at r)}))))))
       vec))

(defn ^{:malli/schema [:=> [:cat] [:vector :Envelope]]}
  waiting
  "Every envelope pending or claimed — not yet retired — each with its identity, read without
   claiming or moving anything. A file that does not read as an envelope is passed over, left for
   the drain that quarantines it."
  []
  (vec (for [dir [(cstate/queue-dir) (claimed-dir)]
             f   (envelope-files dir)
             :let [[envelope err] (read-envelope-file f)]
             :when (and envelope (not err))]
         (with-identity f envelope))))

(defn ^{:malli/schema [:=> [:cat :string] [:map-of :string [:enum :pending :claimed :retired]]]}
  key-states
  "Each taken key starting with `prefix`, and where its envelope stands: :pending while it waits,
   :claimed from its drain until it retires, :retired once its dispatch returned. Read under the
   lock that orders drain! and retire!, so a key is reported in one state; a key never taken is
   absent."
  [prefix]
  (let [in (fn [dir strip]
             (when (fs/exists? dir)
               (for [f (fs/list-dir dir)
                     :let [n (str (fs/file-name f))]
                     :when (and (str/ends-with? n ".edn") (str/starts-with? n (str strip prefix)))]
                 (subs n (count strip) (- (count n) (count ".edn"))))))]
    (ensure-dirs!)
    (io/with-file-lock (keys-lock)
      (fn []
        (merge (zipmap (in (cstate/queue-dir) keyed-prefix) (repeat :pending))
               (zipmap (in (claimed-dir) keyed-prefix) (repeat :claimed))
               (zipmap (in (cstate/fired-keys-dir) "") (repeat :retired)))))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  retire!
  "Retire a claimed envelope once its dispatch returned: a keyed one is moved to fired-keys under
   its key, which keeps the key taken; an unkeyed one is deleted. An envelope with no claim is
   left alone."
  [envelope]
  (when-let [claim (:queue/claim envelope)]
    (fs/delete-if-exists (threw-file claim))
    (when (fs/exists? claim)
      (if (keyed? claim)
        (let [dest (fs/path (cstate/fired-keys-dir) (str (key-of claim) ".edn"))]
          (fs/create-dirs (cstate/fired-keys-dir))
          (io/with-file-lock (keys-lock)
            (fn [] (fs/move claim dest {:atomic-move true :replace-existing true}))))
        (fs/delete claim)))))
