(ns nido.session.casualties
  "Which sessions were up when the host went down, kept past the housekeeping that clears them.

   A registry entry registered before the current host boot died with the host, whatever else is
   true of it: nothing registered then can still be running. An entry with no readable
   registration time is taken as registered before it, as the prune already takes it as old. That
   test is the one thing this module decides, and it is what the prune never drew — to the prune a
   boot reads as a crash. The record is kept apart from the per-instance state root, so the reclaim
   that deletes an instance's state cannot delete the account of it.

   What it stores is only what cannot be recomputed: the entries as they were, and which of them a
   revive has settled. Whether a casualty is still unsettled is derived each time it is asked — its
   worktree still exists, no revive settled it, and no registry entry registered after its boot
   names that session.

   A casualty is one session's, known by its project and its name (`held-key`): the sessions of one
   workstream share an instance, and each is a container that is lost, and comes back, by itself."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.io :as io]
   [nido.platform.process :as process]
   [nido.session.state :as sstate]))

(defn- instant [ts]
  (try (java.time.Instant/parse ts) (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :map]] :boolean]}
  pre-boot?
  "Whether a registry entry was registered before the host boot: by the boot's id where the entry
   names the one it was registered in, as `sstate/registered-before-boot?` reads it, by the instant
   the boot began otherwise. False when the boot is unknown — nothing can be classified against it."
  [entry boot]
  (boolean
   (if (and (:host-boot entry) (:id boot))
     (not= (:host-boot entry) (:id boot))
     (when-let [began (some-> (:began-at boot) instant)]
       (let [at (some-> (:created-at entry) str instant)]
         (or (nil? at) (.isBefore ^java.time.Instant at began)))))))

(defn- record-path [boot-id]
  (str (fs/path (sstate/casualties-dir) (str boot-id ".edn"))))

(defn- held-key
  "What names the session registry entry `entry` of instance `instance-id` records: [project session],
   or the instance id for an entry that names no session."
  [{:keys [instance-id entry]}]
  (let [{:keys [project-name session-name]} entry]
    (if (and (string? project-name) (string? session-name)) [project-name session-name] instance-id)))

(defn- adding
  "Held entries `have` with those of `more` whose session is not among them, each once."
  [have more]
  (first (reduce (fn [[acc ks] h]
                   (let [k (held-key h)] (if (ks k) [acc ks] [(conj acc h) (conj ks k)])))
                 [(vec have) (into #{} (map held-key) have)]
                 more)))

(defn- parse-casualty
  "One held entry as a Casualty, or nil when it does not carry what a Casualty needs."
  [boot-id {:keys [instance-id entry lost-at]}]
  (let [{:keys [project-name project-dir created-at runtime-key session-name]} entry]
    (when (and (string? instance-id) (string? project-name) (string? project-dir))
      (cond-> {:boot-id       boot-id
               :instance-id   instance-id
               :key           (held-key {:instance-id instance-id :entry entry})
               :project       project-name
               :worktree      project-dir
               :registered-at (when (string? created-at) created-at)
               :runtime-key   (when (string? runtime-key) runtime-key)
               :session       (when (string? session-name) session-name)}
        ;; a container's own stop (`record-stopped!`): one record holds every stop of a minute
        (string? lost-at) (assoc :lost-at lost-at)))))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] :Holding]}
  record!
  "Hold every pre-boot entry among those given in the current boot's record. Idempotent per
   session and boot: a session already held keeps the entry it was first held with. An entry
   that names no instance, project or worktree is no session anything could bring back, and is
   not held."
  [entries]
  (if-let [boot (process/host-boot)]
    (let [held (->> entries
                    (filter #(pre-boot? % boot))
                    (keep (fn [e] (let [h {:instance-id (:instance-id e) :entry e}]
                                    (when (parse-casualty (:id boot) h) h))))
                    (adding []))]
      (try
        (when (seq held)
          (io/update-edn! (record-path (:id boot))
                          (fn [rec]
                            {:boot       boot
                             :casualties (adding (:casualties rec) held)
                             :settled    (or (:settled rec) #{})})))
        {:outcome :held :held (vec (keep #(parse-casualty (:id boot) %) held))}
        (catch Exception e
          {:outcome :failed :error (or (ex-message e) (str e))})))
    {:outcome :no-boot}))

(def ^{:malli/schema :int} stopped-grace-ms
  "How long a session's container may stand stopped with its registry entry still there before it
   is taken for a casualty: longer than a down takes between stopping the container (30 s at most)
   and removing the entry, so no down in progress is ever held."
  (* 2 60 1000))

(defn ^{:malli/schema [:=> [:cat [:sequential :map] [:map-of :string :map] :int] [:sequential [:tuple :map :map]]]}
  stopped
  "The registry `entries` whose session's container the runtime stopped with no word to nido — a
   Docker daemon restart, which stops every session container (never restarted by the runtime) and
   leaves the host boot as it was: an entry naming a `:container` that `states` ({name {:running
   bool :finished-at iso}}) holds not running, stopped after the entry was registered and at least
   `stopped-grace-ms` before `now-ms`. Each answered as [boot entry], the boot a stop of its own —
   {:id stopped-<minute> :began-at <stop>} — so the stops of one daemon restart share one
   record. Pure."
  [entries states now-ms]
  (vec
   (for [e entries
         :let [st (get states (str (:container e)))
               at (some-> (:finished-at st) str instant)
               reg (some-> (:created-at e) str instant)]
         :when (and (:container e) st (false? (:running st)) at
                    (or (nil? reg) (.isAfter ^java.time.Instant at reg))
                    (>= (- now-ms (.toEpochMilli ^java.time.Instant at)) stopped-grace-ms))]
     [{:id (str "stopped-" (str/replace (subs (str at) 0 16) #"[^0-9T]" ""))
       :began-at (str at)}
      e])))

(defn ^{:malli/schema [:=> [:cat [:sequential [:tuple :map :map]]] :Holding]}
  record-stopped!
  "Hold each [boot entry] `stopped` answered in its boot's record, as `record!` holds a reboot's:
   idempotent per session and boot, so `session:revive` offers each, and a session brought up
   since (registered after its stop) is owed nothing."
  [pairs]
  (try
    (doseq [[boot es] (group-by first pairs)
            :let [held (vec (keep (fn [[_ e]] (let [h {:instance-id (:instance-id e) :entry e
                                                       ;; its own container's stop, not the
                                                       ;; record's (the first held that minute)
                                                       :lost-at (:began-at boot)}]
                                               (when (parse-casualty (:id boot) h) h)))
                                  es))]
            :when (seq held)]
      (io/update-edn! (record-path (:id boot))
                      (fn [rec]
                        {:boot       (or (:boot rec) boot)
                         :casualties (adding (:casualties rec) held)
                         :settled    (or (:settled rec) #{})})))
    {:outcome :held :held (vec (keep (fn [[b e]] (parse-casualty (:id b) {:instance-id (:instance-id e) :entry e
                                                                          :lost-at (:began-at b)}))
                                     pairs))}
    (catch Exception e
      {:outcome :failed :error (or (ex-message e) (str e))})))

(defn- registered-since?
  "Whether the registry names casualty `c`'s session in an entry registered after `began-at` — the
   session came back up after the boot it died at — or in one that names that boot, whatever the
   clock said; the entry it was held with is none. One of the two that names no session is compared
   by its instance."
  [registry c began-at]
  (let [began (instant began-at)
        same? (fn [entry]
                (let [k (held-key {:instance-id (:instance-id entry) :entry entry})]
                  (if (and (vector? k) (vector? (:key c)))
                    (= k (:key c))
                    (= (:instance-id entry) (:instance-id c)))))]
    (boolean
     (some (fn [entry]
             (and (same? entry)
                  (not= (:created-at entry) (:registered-at c))
                  (or (= (:host-boot entry) (:boot-id c))
                      (when-let [at (some-> (:created-at entry) str instant)]
                        (and began (.isAfter ^java.time.Instant at began))))))
           (vals registry)))))

(defn- read-record
  "A record file as {:boot :casualties [Casualty …] :settled #{…} :whole? bool}, or nil when the
   file does not parse. An entry that does not parse to a Casualty is dropped and the record
   marked not whole — reported, never silently taken as empty, and never costing the entries
   beside it."
  [path]
  (try
    (let [{:keys [boot casualties settled] :as rec} (io/read-edn path)
          parsed (mapv #(parse-casualty (:id boot) %) casualties)]
      (when (and (map? rec) (string? (:id boot)) (string? (:began-at boot)))
        {:boot boot :casualties (filterv some? parsed) :settled (set settled)
         :whole? (every? some? parsed)}))
    (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat] :Unsettled]}
  unsettled
  "Every casualty of every boot that is still owed a revive: its worktree still exists, no revive
   settled it, and no registry entry registered after its boot names that session. A session that
   died in two boots is owed once, at the newer — and a revive or a dismiss that settled it there
   settles it at the older too: a reboot holds one session twice, in the boot's record and in the
   record of its container's stop at shutdown (`stopped`), and one dismiss answers both
   (r5-sessions N1). A mark by instance, as a record from before holds them, answers for every session
   of that instance lost by then, in its own record and in older ones. `:settled` is when the newest loss a revive or a dismiss answered began, by the
   [project session] it was answered for."
  []
  (let [dir      (sstate/casualties-dir)
        files    (if (fs/directory? dir) (sort (map str (fs/glob dir "*.edn"))) [])
        registry (sstate/read-registry)
        read     (map (juxt identity read-record) files)
        by-inst  (for [[_ {:keys [boot settled]}] read :when boot, k settled :when (string? k)]
                   [k (instant (:began-at boot))])
        since?   (fn [id at]
                   (some (fn [[k marked]] (and (= k id) at marked (not (.isAfter ^java.time.Instant at marked)))) by-inst))
        held     (for [[_ {:keys [boot casualties settled]}] read
                       :when boot
                       c casualties
                       :let [at (instant (:began-at boot))]]
                   {:at at :began-at (:began-at boot) :c c
                    :settled? (boolean (or (contains? settled (:key c)) (contains? settled (:instance-id c))
                                           (since? (:instance-id c) at)))})
        newest   (->> held
                      (group-by (comp :key :c))
                      vals
                      (map (fn [hs] (reduce (fn [a b] (if (and (:at b) (or (nil? (:at a)) (.isAfter ^java.time.Instant (:at b) (:at a)))) b a))
                                            hs))))
        owed     (for [{:keys [c began-at settled?]} newest
                       :when (and (not settled?)
                                  (fs/directory? (:worktree c))
                                  ;; brought up since ITS loss, not since the record's first
                                  ;; stop that minute (r8-sessions N3)
                                  (not (registered-since? registry c (or (:lost-at c) began-at))))]
                   ;; when the session was lost — its own container's stop where one was held
                   ;; (a dockerd restart: each container stops at its own instant, r7-sessions I2),
                   ;; else the boot or the export its record names — which is what a
                   ;; conversation's last event is read against
                   (assoc c :lost-at (or (:lost-at c) began-at)))
        answered (reduce (fn [acc [k at]] (update acc k #(if (or (nil? %) (pos? (compare at %))) at %)))
                         {}
                         (for [[_ {:keys [boot settled]}] read :when boot, k settled :when (vector? k)]
                           [k (:began-at boot)]))]
    (cond-> {:casualties (->> owed
                              (sort-by (juxt :instance-id (comp str :session)))
                              vec)
             :unreadable (vec (keep (fn [[f rec]] (when-not (:whole? rec) f)) read))}
      (seq answered) (assoc :settled answered))))

(defn ^{:malli/schema [:=> [:cat [:sequential :Casualty]] :boolean]}
  settle!
  "Mark casualties settled — brought up or reopened by a revive, or dismissed by a person —
   answering whether every mark was written."
  [casualties]
  (try
    (doseq [[boot-id cs] (group-by :boot-id casualties)]
      (io/update-edn! (record-path boot-id)
                      (fn [rec]
                        (when-not rec
                          (throw (ex-info "no casualty record for that boot" {:boot-id boot-id})))
                        (update rec :settled (fnil into #{}) (map :key cs)))))
    true
    (catch Exception _ false)))

(defn ^{:malli/schema [:=> [:cat [:sequential :string]] [:vector :CasualtyRecord]]}
  take-projects!
  "Remove every casualty of the named projects, settled or not, from every boot's record and
   answer, per boot, the part of its record they made up — {:boot :casualties [entry …] :settled
   #{mark …}}, their entries verbatim and which of their sessions were settled, one settled through
   another's casualty (`nido.coordinator.work/owed-revivals`) among them — split's half in the
   clutch it moves them out of. A record left with no casualty is deleted."
  [projects]
  (let [ps  (set (map name projects))
        dir (sstate/casualties-dir)]
    (vec
     (for [f (if (fs/directory? dir) (sort (map str (fs/glob dir "*.edn"))) [])
           :let [taken (atom nil)]
           :when (do (io/update-edn!
                      f (fn [{:keys [casualties settled] :as rec}]
                          (let [mine? #(ps (str (get-in % [:entry :project-name])))
                                gone  (filterv mine? casualties)
                                ids   (into #{} (mapcat (juxt held-key :instance-id)) gone)
                                its?  #(or (contains? ids %) (and (vector? %) (contains? ps (first %))))]
                            (when (seq gone)
                              (reset! taken {:boot (:boot rec) :casualties gone
                                             :settled (into #{} (filter its?) settled)}))
                            (-> rec
                                (assoc :casualties (vec (remove mine? casualties)))
                                (assoc :settled (into #{} (remove its?) settled))))))
                     @taken)]
       (do (when (empty? (:casualties (io/read-edn f))) (fs/delete-if-exists f))
           @taken)))))

(defn ^{:malli/schema [:=> [:cat [:vector :CasualtyRecord]] :any]}
  put!
  "Add the records take-projects! answered, each into its boot's record as it was, settled marks
   included — split's half, in a child acting for the clutch they move into. A session already
   held in a boot's record keeps what it holds."
  [records]
  (doseq [{:keys [boot casualties settled]} records]
    (io/update-edn! (record-path (:id boot))
                    (fn [rec]
                      {:boot       (or (:boot rec) boot)
                       :casualties (adding (:casualties rec) casualties)
                       :settled    (into (set (:settled rec)) settled)}))))
