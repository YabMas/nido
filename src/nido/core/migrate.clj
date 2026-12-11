(ns nido.core.migrate
  "The one-time translation of a clutch's `core.db` into Murmur's log (`murmur.db`) and blob store
   beside it. HIDES how history recorded as events becomes facts of base relations.

   Each command becomes one transaction (`core.db` commits a command's events at consecutive
   positions of one stream), its events translated into facts by `nido.core.facts` — the
   translation every later commit goes through too. What control keeps and the log does not —
   each review claim still taken, with the lease its last renewal set — is written to
   `control.edn` beside the log, which control starts from.

   The translation reads `core.db` only and writes only its target directory. A finished run is
   continued by the next (`:tx-meta`'s :src-pos), so running it again at cutover appends only what
   was committed since; a run that did not finish, or one of a different translation, is never
   continued — the target is translated again from nothing (`migrate.edn` records which)."
  (:require [clojure.data :as data]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.walk :as walk]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [nido.core.domain :as domain]
            [nido.core.facts :as facts]
            [nido.core.fold :as fold]
            [nido.core.legacy-store :as store]
            [nido.core.store :as live]
            [nido.core.vocab :as vocab]
            [nido.libraries.murmur.blob :as blob]
            [nido.libraries.murmur.log :as mlog]
            [nido.libraries.murmur.vocab :as mvocab]
            [nido.platform.clutch :as clutch])
  (:import (java.security MessageDigest)))

;; ── values ───────────────────────────────────────────────────────────────────

(defn- sha256 [^bytes bs]
  (apply str (map #(format "%02x" %) (.digest (MessageDigest/getInstance "SHA-256") bs))))

;; ── the run ──────────────────────────────────────────────────────────────────

(defn- vocabulary []
  (let [r (mvocab/vocabulary vocab/declaration)]
    (or (:ok r) (throw (ex-info "nido's vocabulary is refused" r)))))

(defn- last-written
  "What the log at `log` last wrote: its position, and the command and `core.db` position its
   :tx-meta names — or nil for an empty log."
  [log]
  (let [last ((get-in log [:storage :last]))]
    (when (pos? last)
      (let [meta (some (fn [{:keys [rel row]}] (when (= :tx-meta rel) row))
                       (:changes (first (mlog/read-from log (dec last) {:limit 1}))))]
        (when-not meta (throw (ex-info "the log's last transaction names no :tx-meta" {:pos last})))
        {:pos last :cmd (:cmd meta) :src-pos (:src-pos meta)}))))

(defn- translator
  "A digest of the code that decides what a command translates to — this namespace, the
   vocabulary, the fold whose states it reads, the store's reading of old names, and the clutch's
   reading of paths — so a log is only ever continued by the translation that began it."
  []
  (sha256 (.getBytes (apply str (map #(slurp (io/resource %))
                                     ["nido/core/migrate.clj" "nido/core/facts.clj" "nido/core/vocab.clj" "nido/core/domain.clj"
                                      "nido/core/legacy_store.clj" "nido/core/legacy-names.edn"
                                      "nido/platform/clutch.clj"]))
                     "UTF-8")))

(def ^:private own-files
  "What a run writes into its target, and all `:fresh` removes from it: the target may be the
   core's own directory, which holds the live store beside them."
  ;; in the order removed: the run file first, and the log's WAL before the log, so a WAL never
  ;; outlives the database it belongs to
  ["migrate.edn" ".migrate.edn.tmp" "murmur.db-wal" "murmur.db-shm" "murmur.db" "blobs" "control.edn"
   ".control.edn.tmp" "accounting.edn" ".accounting.edn.tmp" "answers.edn" ".answers.edn.tmp"
   "migrate-report.edn"])

(defn- run-file ^java.io.File [to] (io/file to "migrate.edn"))

(defn- read-run
  "What `migrate.edn` under `to` records of the run that wrote it, or nil when there is none."
  [to]
  (let [f (run-file to)] (when (.exists f) (edn/read-string (slurp f)))))

(defn- spit-durably!
  "Write `text` to `f` so that after a crash of the machine `f` holds it or what it held before:
   a temporary file forced to disk, renamed over `f`, and the directory forced."
  [^java.io.File f ^String text]
  (let [tmp (io/file (.getParentFile f) (str "." (.getName f) ".tmp"))]
    (with-open [ch (java.nio.channels.FileChannel/open
                    (.toPath tmp)
                    (into-array java.nio.file.OpenOption
                                [java.nio.file.StandardOpenOption/CREATE java.nio.file.StandardOpenOption/WRITE
                                 java.nio.file.StandardOpenOption/TRUNCATE_EXISTING]))]
      (.write ch (java.nio.ByteBuffer/wrap (.getBytes text "UTF-8")))
      (.force ch true))
    (java.nio.file.Files/move (.toPath tmp) (.toPath f)
                              (into-array java.nio.file.CopyOption [java.nio.file.StandardCopyOption/ATOMIC_MOVE]))
    (with-open [ch (java.nio.channels.FileChannel/open (.toPath (.getParentFile f))
                                                       (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/READ]))]
      (.force ch true))))

(defn- remove-own! [^java.io.File to]
  (doseq [n own-files :let [f (io/file to n)] :when (.exists f)]
    (doseq [^java.io.File x (reverse (file-seq f))]
      (when-not (.delete x) (throw (ex-info (str "could not remove " x) {:file (str x)}))))))

(defn- refuse! [to why data]
  (throw (ex-info (str why "; run again with :fresh true, which removes only the translation's own files in "
                       to " (" (str/join ", " own-files) ")")
                  (assoc data :to (str to)))))

(defn- begin!
  "Record, durably and before anything else is written, that a run of translator `t` for home
   `home` is writing into `to` — after refusing one that would mix its transactions with another's:
   anything an unrecorded or unfinished run left (written without forcing each write, so after a
   crash of the machine it may name blobs never kept, or keep a blob cut short), or a log begun by
   a different translation or for a different home. A refused target is translated again from
   nothing (`:fresh`)."
  [to t home]
  (let [f (run-file to)
        prior (read-run to)
        leftovers (seq (filter #(.exists (io/file to %)) ["murmur.db" "blobs"]))]
    (cond (and prior (not (:finished? prior)))
          (refuse! to "an earlier run did not finish" {:run prior})
          (and (not prior) leftovers)
          (refuse! to "it holds files no recorded run finished" {:files (vec leftovers)})
          (and prior (not= t (:translator prior)))
          (refuse! to "it was written by another version of the translation" {:was (:translator prior) :now t})
          (and prior (not= home (:home prior)))
          (refuse! to "it was written for another home" {:was (:home prior) :now home}))
    (spit-durably! f (pr-str {:translator t :home home :finished? false}))))

(defn- finish!
  "Record the run finished, having read `core.db` to position `src-pos` — past the last command it
   wrote a transaction for, where the last ones translated to nothing."
  [to t home src-pos]
  (spit-durably! (run-file to) (pr-str {:translator t :home home :finished? true :src-pos src-pos})))

(defn- refuse-live!
  "Refuse a target whose log the core already commits to: its last transaction was committed live
   — it names no `core.db` position — so there is nothing left to translate, and a run would mix
   its transactions with the core's."
  [^java.io.File to v]
  (when (.exists (io/file to "murmur.db"))
    (let [lg (mlog/open (str to "/murmur.db") v {:read-only true})
          done (try (last-written lg) (finally (mlog/close! lg)))]
      (when (and done (nil? (:src-pos done)))
        (throw (ex-info (str "the core already runs on the log in " to
                             ": its history was carried, and nothing is translated onto it again")
                        {:refused :live-log :to (str to) :log done}))))))

(defn- reading
  "The home the store at `from`, translated into the directory `to`, is read under, and the
   rehomer its old absolute paths are read through: `home` and `rehome` when given, else the
   current clutch's own when `from` is its `core/core.db`, else the directory `to` lies in and
   no rebasing."
  [from ^java.io.File to home rehome]
  (let [[tag c] (clutch/current)
        own? (and (= :clutch tag)
                  (= (.getCanonicalFile (io/file from)) (.getCanonicalFile (io/file (:home c) "core" "core.db"))))]
    {:home (or (some-> home io/file .getCanonicalFile str)
               (if own? (str (.getCanonicalFile (io/file (:home c)))) (str (.getParentFile to))))
     :rehome (or rehome (if own? (clutch/rehomer) identity))}))

(defn ^{:malli/schema [:=> [:cat :map] :map]} migrate!
  "Translate the store at `from` (a `core.db`) into the directory `to`: `murmur.db` and `blobs/`
   (`:fresh true` first removes what an earlier run wrote there, and nothing else). Continues after
   what an earlier finished run of the same translation wrote, having replayed the commands it
   wrote to the same count; refuses anything else. Paths written before the store named them
   home-relatively are read through `rehome` and kept relative to `home`: by default the current
   clutch's home and rehomer when the store is that home's `core/core.db`, else the directory `to`
   lies in and no rebasing. Answers a report of what was written and dropped."
  [{:keys [from to progress home rehome fresh]}]
  (let [to (.getCanonicalFile (io/file to))
        _ (.mkdirs to)
        v (vocabulary)
        _ (refuse-live! to v)
        _ (when fresh (remove-own! to))
        {:keys [home rehome]} (reading from to home rehome)
        t (translator)
        _ (begin! to t home)
        blobs (blob/directory (str to "/blobs") {:root (str (.getParentFile to)) :bulk true})
        log (mlog/open (str to "/murmur.db") v {:blobs blobs :bulk true})
        done (try (last-written log) (catch Exception e (mlog/close! log) (throw e)))
        resume (:src-pos done 0)
        src (store/open-reader (str from))
        t0 (System/currentTimeMillis)
        seen (java.util.HashSet.)
        ;; every command a transaction carries: the rest are answered by control
        written (java.util.HashSet.)
        report (volatile! {:commands 0 :written 0 :empty 0 :rows {} :dropped {} :blobs 0 :blob-bytes 0})
        state (volatile! {:ctx {} :tx 0 :pending nil :last-cmd nil :checked? (nil? done) :scanned 0})
        ;; Replaying, a command's rows are only counted: what a value's blob would be is not asked.
        put-live (fn [v] (let [bs (vocab/blob-bytes v)]
                           (vswap! report #(-> % (update :blobs inc) (update :blob-bytes + (alength ^bytes bs))))
                           (blob/put! blobs bs)))
        put-dry (constantly "replayed")
        check! (fn []
                 ;; The replay reached what the log holds: the same count of transactions, the last
                 ;; one the same command. Anything else — events gone from `core.db` since, a
                 ;; different translation — is refused before a transaction more is written.
                 (let [{:keys [tx last-cmd]} @state]
                   (when-not (and (= tx (:pos done)) (= last-cmd (:cmd done)))
                     (refuse! to "replaying the store does not reach what the log holds"
                              {:log done :replayed {:tx tx :cmd last-cmd}}))
                   (vswap! state assoc :checked? true)))
        flush! (fn []
                 (when-let [{:keys [ws cmd events src-pos]} (:pending @state)]
                   (when-not (.add seen cmd)
                     (throw (ex-info "a command's events are not consecutive" {:cmd cmd :pos src-pos})))
                   (let [write? (> src-pos resume)
                         _ (when (and write? (not (:checked? @state))) (check!))
                         {:keys [tx ctx]} @state
                         next-tx (inc tx)
                         {ctx' :ctx rows :rows dropped :dropped}
                         (facts/translate ctx ws next-tx (mapv :event events) (if write? put-live put-dry))]
                     (vswap! report update :commands inc)
                     (when write?
                       (vswap! report update :dropped #(merge-with + % dropped)))
                     (if (empty? rows)
                       (do (vswap! state assoc :ctx ctx' :pending nil)
                           (when write? (vswap! report update :empty inc)))
                       (do
                         (.add written cmd)
                         (when write?
                           (let [at (some->> events (keep (comp :at :event)) (filter int?) seq (apply max))
                                 changes (conj (vec (map-indexed (fn [i [rel row]]
                                                                   {:op :assert :rel rel :key [ws next-tx i]
                                                                    :row (assoc row :ws ws :tx next-tx :i i :f rel)})
                                                                 rows))
                                               {:op :assert :rel :tx-meta :key [cmd]
                                                :row (facts/prune {:cmd cmd :tx next-tx :ws ws :at at :src-pos src-pos})})
                                 r (mlog/append! log changes)]
                             (when-let [f (:failed r)]
                               (throw (ex-info (str "the log refused command " cmd ": " (:why f)) {:failed f :cmd cmd})))
                             (when (not= next-tx (:ok r))
                               (throw (ex-info "the log appended at an unexpected position" {:want next-tx :got r})))
                             (vswap! report #(-> % (update :written inc)
                                                 (update :rows (fn [m] (merge-with + m (frequencies (map first rows)))))))
                             (when (and progress (zero? (mod (:written @report) 5000)))
                               (progress @report))))
                         (vswap! state assoc :ctx ctx' :tx next-tx :last-cmd cmd :pending nil))))))
        ok? (volatile! false)]
    (try
      (binding [facts/*home* {:home home :rehome rehome}]
        (store/scan src 0
                    (fn [_ {:keys [pos ws cmd-key] :as ev}]
                      (vswap! state update :scanned max pos)
                      (let [p (:pending @state)]
                        (if (and p (= cmd-key (:cmd p)))
                          (do (when (not= ws (:ws p))
                                (throw (ex-info "a command spans two streams" {:cmd cmd-key :ws [ws (:ws p)]})))
                              (vswap! state update :pending #(-> % (update :events conj ev) (assoc :src-pos pos))))
                          (do (flush!)
                              (vswap! state assoc :pending {:ws ws :cmd cmd-key :events [ev] :src-pos pos})))))
                    nil)
        (flush!))
      (when-not (:checked? @state) (check!))
      ;; What control holds and the log does not: each claim still taken, with the lease its
      ;; last renewal set — expired or not, control decides at the cutover's clock.
      (let [claims (into (sorted-map) (keep (fn [[ws st]] (when-let [c (:review-claim st)] [ws c])))
                         (get-in @state [:ctx :states]))]
        (spit-durably! (io/file to "control.edn") (with-out-str (pprint/pprint {:review-claims claims})))
        ;; The AccountingRows the old store kept, as the code of their time folded them: the log
        ;; accounts what it translated by them, and derives only what is committed onto it.
        (let [rows (store/kept-accounting src)]
          (spit-durably! (io/file to "accounting.edn")
                         (binding [*print-length* nil *print-level* nil *print-namespace-maps* false] (pr-str rows)))
          (vswap! report assoc :accounting-rows (count rows)))
        ;; Every command answered without a transaction of the log — a refusal, or events the log
        ;; keeps nothing of — answered by control as the old store answered it, so a key sent
        ;; again is never decided again.
        (let [answers (store/kept-answers src #(.contains written %))]
          (spit-durably! (io/file to "answers.edn")
                         (binding [*print-length* nil *print-level* nil *print-namespace-maps* false] (pr-str answers)))
          (vswap! report assoc :answers (count answers)))
        (vswap! report assoc :claims-held (count claims)))
      ;; The blobs and the log were written without forcing each to disk; the blobs are made
      ;; durable before the log is closed, so no transaction is kept naming a blob that was not.
      (blob/sync! blobs)
      (vreset! ok? true)
      (assoc @report :resumed-after resume :log-position (:tx @state) :home home
             :ms (- (System/currentTimeMillis) t0))
      (catch Throwable e
        ;; closing after a failure must not hide it
        (try (store/close src) (catch Throwable c (.addSuppressed e c)))
        (try (mlog/close! log) (catch Throwable c (.addSuppressed e c)))
        (throw e))
      (finally
        (when @ok?
          (store/close src)
          (mlog/close! log)
          ;; only once the log is closed is it durable whole
          (finish! to t home (:scanned @state)))))))

(defn ^{:malli/schema [:=> [:cat :map] :int]} write-answers!
  "Write `answers.edn` into `to` — the core's directory, its log already the store — from the
   store at `from`: every command the old store answered that no transaction of the log carries,
   which the store takes into control once, when it next opens for writing. For a store cut over
   before migrations carried them. Answers how many it wrote."
  [{:keys [from to]}]
  (let [to (.getCanonicalFile (io/file to))
        lg (mlog/open (str to "/murmur.db") (vocabulary) {:read-only true})
        cmds (try (into #{} (keep (fn [{:keys [changes]}] (some #(when (= :tx-meta (:rel %)) (get-in % [:row :cmd])) changes)))
                        (mlog/read-from lg 0))
                  (finally (mlog/close! lg)))
        src (store/open-reader (str from))
        answers (try (store/kept-answers src cmds) (finally (store/close src)))]
    (spit-durably! (io/file to "answers.edn")
                   (binding [*print-length* nil *print-level* nil *print-namespace-maps* false] (pr-str answers)))
    (count answers)))

(defn- parse-args [args]
  (into {} (for [[k v] (partition 2 args)] [(keyword (str/replace k #"^:" "")) v])))

;; ── verification ─────────────────────────────────────────────────────────────

(defn- comparable
  "Stream state `st` with what the rulings change taken out of it, so the state `core.db`'s events
   fold to and the one the log's facts fold to can be compared whole: every home-relative path in
   the form the log keeps; inbox items and the items a Job heard counted without their ids,
   which the row they were heard from renames — a failure heard again before the first was
   counted once; and what control keeps — the inbox counter, the running sources, a claim's
   renewed lease, a Job's waiting mark, a unit's open provision attempt — left out."
  [st]
  (let [st (walk/postwalk #(if (and (map? %) (= 1 (count %)) (string? (:home-relative %))) (vocab/kept-path %) %)
                          st)
        items (fn [m] (reduce-kv (fn [acc it n] (assoc acc it (if (= :session-failed (:kind it)) 1 n)))
                                 {} (frequencies (map #(dissoc % :id) (vals m)))))]
    (-> st
        (update :inbox items)
        (dissoc :inbox-seq :running-sources)
        (update :review-claim #(some-> % (dissoc :lease-until)))
        (update :units (fn [us] (update-vals us #(cond-> % (:session %) (update :session dissoc :attempt)))))
        (update :jobs (fn [js] (update-vals js #(cond-> (dissoc % :waiting-memory)
                                                  (:hears %) (update :hears items))))))))

(defn- as-kept
  "Stream state `st` folded from `core.db`'s events with the paths the translation keeps as
   :path attributes — a unit's session directory and the directories it may write — read as it
   reads them (`kept`, under `*home*`): a path written before the store named its home's files
   home-relatively is rebased and made relative where the translation made it so."
  [st]
  (update st :units (fn [us] (update-vals us (fn [u]
                                              (cond-> u
                                                (get-in u [:session :cwd]) (update-in [:session :cwd] facts/kept)
                                                (get-in u [:session :writable]) (update-in [:session :writable] #(mapv facts/kept %))))))))

(defn- as-read
  "Old state `st` as a reader of this home reads it: a path an earlier home wrote rebased by the
   rehomer the translation used, as the store reads it back."
  [st]
  (let [{:keys [home rehome]} facts/*home*]
    (clutch/resolve-home-refs home st rehome)))

(defn- relative
  "Value `x` with every string naming a path under the home the translation read under
   (`facts/*home*`) named relative to it, as the log keeps it: the store reads them back under its
   home, the old fold as they were stored."
  [x]
  (let [pre (str (:home facts/*home*) "/")]
    (walk/postwalk #(if (and (string? %) (str/starts-with? % pre)) (subs % (count pre)) %) x)))

(defn ^{:malli/schema [:=> [:cat :map] :map]} verify
  "Compare every stream's state folded from the log under `to` (`nido.core.fold`, blobs read
   whole) with the state the events of `from` fold to (`domain/evolve`), once what the rulings
   change is taken out of both (`comparable`), paths read under the home and rehomer the
   translation used (`reading`; by default the home its run recorded). Where `to` is the
   directory `from` lies in — the core's own — the store is also opened as the core opens it
   (`nido.core.store/open-reader`), and each state it reads compared the same way. Answers
   {:streams n :differ {ws [old new]} :opened {:differ {ws [old new]}} | {:refused why}}, the
   differences as `clojure.data/diff` gives them; a translation that holds differs nowhere."
  [{:keys [from to home rehome]}]
  (let [to (.getCanonicalFile (io/file to))
        v (vocabulary)
        bs (blob/directory (str to "/blobs"))
        lg (mlog/open (str to "/murmur.db") v {:read-only true})
        facts (try (reduce (fn [m {:keys [changes]}]
                             (reduce (fn [m {:keys [rel row]}]
                                       (if (= :tx-meta rel) m (update m (:ws row) (fnil conj []) row)))
                                     m changes))
                           {} (mlog/read-from lg 0))
                   (finally (mlog/close! lg)))
        st (store/open-reader (str from))
        olds (try (persistent! (store/scan st 0 (fn [m {:keys [ws event]}]
                                                  (assoc! m ws (domain/evolve (get m ws domain/empty-state) event)))
                                           (transient {})))
                  (finally (store/close st)))
        wss (sort (distinct (concat (keys olds) (keys facts))))]
    (binding [facts/*home* (reading from to (or home (:home (read-run to))) rehome)
              fold/*fetch* (fn [d] (vocab/blob-value (or (blob/fetch bs d)
                                                         (throw (ex-info "a blob the log names is not held" {:digest d})))))]
      {:streams (count wss)
       :opened (when (= to (.getCanonicalFile (.getParentFile (.getCanonicalFile (io/file from)))))
                 (try
                   (let [r (live/open-reader (str from))]
                     (try {:differ (into (sorted-map)
                                         (keep (fn [ws]
                                                 (let [[a b] (data/diff (comparable (relative (as-kept (as-read (get olds ws domain/empty-state)))))
                                                                        (comparable (relative (as-kept (live/state r ws)))))]
                                                   (when (or a b) [ws [a b]]))))
                                         wss)}
                          (finally (live/close r))))
                   (catch clojure.lang.ExceptionInfo e {:refused (ex-message e)})))
       :differ (into (sorted-map)
                     (keep (fn [ws]
                             (let [new (or (fold/state (reduce fold/apply-row nil (sort-by fold/order (get facts ws))))
                                           domain/empty-state)
                                   [a b] (data/diff (comparable (as-kept (get olds ws domain/empty-state)))
                                                    (comparable new))]
                               (when (or a b) [ws [a b]]))))
                     wss)})))

(defn -main
  "`run :from <core.db> :to <dir>`: translate a clutch's core store into Murmur's log under <dir>."
  [& [verb & args]]
  (case verb
    "run" (let [{:keys [from to home fresh]} (parse-args args)]
            (when-not (and from to) (throw (ex-info "run needs :from <core.db> and :to <dir>" {})))
            (let [r (migrate! {:from from :to to :home home :fresh (= "true" fresh)
                           :progress #(binding [*out* *err*]
                                        (println "migrate ·" (:written %) "transactions written"))})]
              (spit (io/file to "migrate-report.edn") (with-out-str (pprint/pprint r)))
              (pprint/pprint r)
              (shutdown-agents)))
    "answers" (let [{:keys [from to]} (parse-args args)]
                (println "answers ·" (write-answers! {:from from :to to}) "written")
                (shutdown-agents))
    "verify" (let [{:keys [from to]} (parse-args args)
                   {:keys [streams differ opened]} (verify {:from from :to to})]
               (doseq [[ws d] differ] (println ws) (pprint/pprint d))
               (println "verify ·" streams "streams," (count differ) "differ")
               (cond (:refused opened) (println "verify · the core would refuse its store:" (:refused opened))
                     opened (do (doseq [[ws d] (:differ opened)] (println "opened" ws) (pprint/pprint d))
                                (println "verify · opened as the core opens it," (count (:differ opened)) "differ")))
               (shutdown-agents)
               (System/exit (if (or (seq differ) (:refused opened) (seq (:differ opened))) 1 0)))
    (do (println "usage: run :from <core.db> :to <dir> [:home <dir>] [:fresh true]   (a given :home is not rebased onto)")
        (println "       verify :from <core.db> :to <dir>")
        (System/exit 2))))
