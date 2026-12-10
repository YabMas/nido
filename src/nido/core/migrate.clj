(ns nido.core.migrate
  "The one-time translation of a clutch's `core.db` into Murmur's log (`murmur.db`) and blob store
   beside it. HIDES how history recorded as events becomes facts of base relations.

   Each command becomes one transaction (`core.db` commits a command's events at consecutive
   positions of one stream). Each event becomes the rows of `nido.core.vocab`'s families, under the
   schema rulings of 2026-12-10:
   - a fact derivable from other facts is not written: the conductor hearing a blocker answer, a
     Job's AccountingRow and its amendments, a Job admitted in the same command that opened or
     resumed it, a client Job cancelled because its owner ended, a unit-ready mark;
   - what control will keep is not written: provision attempts, review-claim renewals, waiting
     marks, the intake host's running sources — each claim still taken is written, with the lease
     its last renewal set, to `control.edn` beside the log, which control starts from;
   - a provision outcome that changes nothing but the inbox — the same failure again, while the
     conductor has yet to hear the first — is not written: the first is, and every outcome that
     changes the session or puts an item the inbox does not hold;
   - a rebase is its ledger entry, whose :unit and :onto are lifted out of its body, as a landing
     entry's :step is;
   - a Session's accounting is folded into its down;
   - an id the old fold numbered is written into its row: a watch's id, a grant's occurrence, a
     legacy record's seq; an inbox item's id is named by the row it was heard from,
     \"#<tx>.<i>[.<k>] <kind>[ <job>]\", and every Job's :hears is rewritten to those ids (an id no
     row names — never minted, or minted by an event not written — is dropped from it, as the old
     fold ignored hearing an item its inbox did not hold);
   - bodies, specs and other large values go to blobs; a path the core reads becomes a :path.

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
            [nido.core.fold :as fold]
            [nido.core.store :as store]
            [nido.core.vocab :as vocab]
            [nido.libraries.murmur.blob :as blob]
            [nido.libraries.murmur.log :as mlog]
            [nido.libraries.murmur.vocab :as mvocab]
            [nido.platform.clutch :as clutch])
  (:import (java.security MessageDigest)))

;; ── values ───────────────────────────────────────────────────────────────────

(def ^:private ^:dynamic *home*
  "The home the translated store belongs to, and the rehomer its old absolute paths are read
   through — nil keeps every path as written."
  nil)

(defn- kept
  "A path a :path attribute keeps, from the value the old store wrote. A path written before the
   store named its home's files home-relatively is read as the store reads it — rebased when it
   lies under a home this clutch's records came from — and is kept home-relative when it then
   lies under the home."
  [v]
  (let [p (vocab/kept-path v)]
    (if-let [{:keys [home rehome]} (when (and p (str/starts-with? p "/")) *home*)]
      (vocab/kept-path (clutch/home-refs home (rehome p)))
      p)))

(defn- sha256 [^bytes bs]
  (apply str (map #(format "%02x" %) (.digest (MessageDigest/getInstance "SHA-256") bs))))

(defn- prune
  "Row `m` without its nil attributes: an absent attribute and a nil one read alike."
  [m]
  (into {} (remove (comp nil? val)) m))

(defn- body-map
  "The EDN map an entry's `content` holds, or nil when it holds none."
  [content]
  (when (and (string? content) (str/starts-with? (str/triml content) "{"))
    (let [v (try (edn/read-string content) (catch Exception _ nil))]
      (when (map? v) v))))

;; ── one event's rows ─────────────────────────────────────────────────────────

(defn- event-rows
  "The rows event `e` of a stream is written as, each [relation row] (key attributes left to the
   caller), given the stream's state `s` before it and `s'` after; `put` stores a blob's value and
   answers its digest. Nil for an event written as nothing."
  [s s' e put]
  (let [k (:event e)
        b (fn [v] (when (some? v) (put v)))]
    (case k
      ;; streams
      :workstream-created [[:stream-opened {:kind :workstream :identity (:identity e) :imported (:imported e)}]]
      :unit-of-work-started
      (let [uow (:unit-of-work e)]
        [[:stream-opened {:kind :unit-of-work :opening (dissoc uow :payload)
                          :payload (b (:payload uow)) :spec (b (:spec e))}]])
      :journal-opened  [[:stream-opened {:kind :journal :opening (:journal e)}]]
      :loop-opened     [[:stream-opened {:kind :loop :opening (:loop e)}]]
      :session-opened  [[:stream-opened {:kind :session :opening (:session e)}]]
      :operator-opened [[:stream-opened {:kind :operator :opening (:operator e)}]]
      :running-sources-recorded nil

      ;; the workstream
      :identity-revised (vec (for [[a v] (sort-by (comp str key) (:changes e))]
                               [:ws-identity {:attr a :value v}]))
      :workstream-closed    [[:ws-lifecycle {:how :closed}]]
      :workstream-reopened  [[:ws-lifecycle {:how :reopened}]]
      :workstream-discarded [[:ws-lifecycle {:how :discarded}]]
      :handed-over      [[:conductor-input {:how :handed-over :summary (:summary e)}]]
      :arrival-recorded [[:conductor-input {:how :arrived :arrival (:arrival e) :summary (:summary e)}]]
      :conductor-woken  [[:conductor-input {:how :woken :by (:by e)}]]

      ;; the ledger and records
      :entry-appended
      (let [{:keys [row content]} e
            m (when (#{:landing :rebased :rebase-failed} (:kind row)) (body-map content))]
        [[:ledger-entry {:seq (:seq row) :kind (:kind row) :at (:at row) :ext (:ext row)
                         :row (dissoc row :seq :kind :at :ext) :content (put content)
                         :step (when (= :landing (:kind row)) (let [st (:step m)] (when (keyword? st) st)))
                         :unit (when (#{:rebased :rebase-failed} (:kind row)) (:unit m))
                         :onto (when (#{:rebased :rebase-failed} (:kind row)) (:onto m))}]])
      ;; Kept: before 2026-11-27 an answered blocker was never heard, so the entry alone does
      ;; not say whether it woke the conductor.
      :blocker-answer-heard [[:conductor-input {:how :blocker-answered :seq (:seq e)}]]
      :rebase-recorded nil
      :rebase-failure-recorded nil
      :record-appended [[:record {:seq (:record-count s') :kind (get-in e [:record :kind])
                                  :body (put (:record e))}]]
      :loop-ended      [[:loop-ended {:status (:status e) :at (:at e) :rounds (:rounds e)}]]

      ;; units
      :unit-opened
      [[:unit {:unit (:unit e) :project (:project e) :goal (:goal e) :trigger (:trigger e)
               :first-job (b (:first-job e)) :limits (:limits e) :background (:background? e)
               :adopted-cwd (kept (:session-cwd e))}]]
      :unit-goal-retracted [[:unit-end {:unit (:unit e) :how :retracted}]]
      :unit-merged         [[:unit-end {:unit (:unit e) :how :merged}]]
      :unit-finished       [[:unit-end {:unit (:unit e) :how :finished}]]
      :unit-held           [[:unit-hold {:unit (:unit e) :op :held :at (:at e)}]]
      :unit-released       [[:unit-hold {:unit (:unit e) :op :released}]]
      :unknown-recorded    [[:unknown {:unit (:unit e) :key (:key e) :op :recorded}]]
      :unknown-settled     [[:unknown {:unit (:unit e) :key (:key e) :op :settled :how (:how e)}]]
      :landing-order-set   [[:landing {:op :order-set :pairs (:pairs e)}]]
      :landing-begun       [[:landing {:op :begun :unit (:unit e)}]]

      ;; a unit's session
      :provision-attempted nil
      :provision-recorded
      [[:session-outcome {:unit (:unit e) :want (get-in s [:units (:unit e) :session :attempt :want])
                          :outcome (:outcome e) :cwd (kept (:cwd e))
                          :writable (some->> (:writable e) (mapv kept))
                          :session (:session e) :detail (:detail e) :attempt (:attempt e)
                          ;; decided when it was committed, so an outcome from before the rule
                          ;; folds as it did
                          :ready (when (:unit-ready? e) true)}]]
      :session-runtime-recorded [[:session-mark {:unit (:unit e) :op :runtime :session (:session e)}]]
      :session-lost             [[:session-mark {:unit (:unit e) :op :lost}]]
      :provision-retried        [[:session-mark {:unit (:unit e) :op :retried}]]
      :main-moved-noted [[:main-noted {:project (:project e) :commit (:commit e)
                                       :observed-at (:observed-at e) :holding (vec (:holding e))}]]

      ;; jobs
      :job-started
      (let [spec (:spec e)]
        [[:job {:job (:job e) :origin :started :unit (:unit e) :spec (b spec)
                :spec-cwd (kept (:cwd spec)) :rebase-onto (:rebase-onto spec)
                :job-type (:job-type spec) :executor (:executor spec) :hears (:hears e)
                :requests (:requests e) :timeouts (:timeouts e) :at (:at e)}]])
      :job-opened
      (let [spec (:spec e)]
        [[:job {:job (:job e) :origin :opened :spec (b spec) :spec-cwd (kept (:cwd spec))
                :job-type (:job-type spec) :executor (:executor spec) :owner (:owner e)
                :type (:type e) :review (:review e) :launcher (:launcher e)
                :requests (:requests e) :timeouts (:timeouts e) :at (:at e)}]])
      :job-admitted  [[:job-step {:job (:job e) :op :admitted :at (:at e)}]]
      :job-starved   [[:job-step {:job (:job e) :op :starved :at (:at e)}]]
      :job-asked     [[:job-step {:job (:job e) :op :asked :at (:at e) :call (:call e)}]]
      :job-resumed   [[:job-step {:job (:job e) :op :resumed :at (:at e)}]]
      :job-expired   [[:job-step {:job (:job e) :op :expired :at (:at e) :clock (:clock e)}]]
      :job-exhausted [[:job-step {:job (:job e) :op :exhausted :at (:at e) :detail (:detail e)}]]
      :job-ended
      [[:job-step {:job (:job e) :op :ended :at (:at e) :outcome (:outcome e) :detail (:detail e)
                   :actions-unknown (:actions-unknown? e) :launched (:launched e)
                   :output (b (:output e)) :exit (:exit e)}]]
      :job-accounted nil
      :job-metered nil

      ;; attempts
      :attempt-recorded [[:attempt {:job (:job e) :attempt (:attempt e) :op :recorded :at (:at e)
                                    :enclosure (:enclosure e) :bound (:bound e)
                                    :executor-state (:executor-state e)}]]
      :attempt-stuck    [[:attempt {:job (:job e) :attempt (:attempt e) :op :stuck :reason (:reason e)}]]
      :attempt-exited   [[:attempt {:job (:job e) :attempt (:attempt e) :op :exited}]]
      :attempt-metered  [[:attempt {:job (:job e) :attempt (:attempt e) :op :metered :at (:at e)
                                    :conversation (:conversation e) :tokens (:tokens e)
                                    :usage (:usage e)}]]
      :attempt-waiting nil

      ;; calls and asks
      :call-answered  [[:call-resolution {:job (:job e) :how :answered :body (put (:answer e))}]]
      :call-returned  [[:call-resolution {:job (:job e) :how :returned :body (put (:instructions e))}]]
      :operator-ask-raised
      [[:operator-ask {:ask (:ask e) :op :raised :binds (some-> (:binds e) vec) :concerns (:concerns e)
                       :content (b (:content e)) :at (:at e)}]]
      :conductor-stop-raised [[:operator-ask {:ask (:ask e) :op :stop-raised :content (b (:content e))}]]
      :operator-ask-answered [[:operator-ask {:ask (:ask e) :op :answered :answer (b (:answer e)) :by (:by e)}]]
      :operator-ask-withdrawn [[:operator-ask {:ask (:ask e) :op :withdrawn :reason (:reason e) :by (:by e)}]]

      ;; grants, chat, notices
      :grant-given [[:grant {:grant (:grant e) :op :given :by (:by e)
                             :occurrence (get-in s' [:grants (:grant e) :occurrence])}]]
      :grant-spent [[:grant {:grant (:grant e) :op :spent
                             :occurrence (get-in s [:grants (:grant e) :occurrence])}]]
      :chat-posted  [[:chat {:message (:message e) :from :person :text (:text e)
                             :images (some-> (:images e) vec)}]]
      :chat-replied [[:chat {:message (:message e) :from :conductor :text (:text e) :job (:job e)}]]
      :notice-posted [[:notice {:notice (:notice e) :text (:text e)}]]

      ;; review claim and watches
      :review-claim-taken    [[:review-claim {:op :taken :claim (:claim e)}]]
      :review-claim-released [[:review-claim {:op :released}]]
      :review-claim-renewed  nil
      :watch-set       [[:watch {:watch (str "w" (:watch-seq s')) :op :set :spec (:watch e)
                                 :replaces (:replaces e)}]]
      :watch-withdrawn [[:watch {:watch (:watch e) :op :withdrawn}]]
      :watch-fired     [[:watch {:watch (:watch e) :op :fired :how (:how e) :observed (:observed e)}]]

      ;; Session and operator streams
      :session-down [[:session-down {:at (:at e)}]]
      :session-accounted nil
      :chat-enclosure-opened [[:chat-enclosure {:enclosure (:enclosure e) :at (:at e)}]]
      :chat-conversation-recorded [[:chat-conversation {:conversation (:conversation e) :at (:at e)}]]
      :operator-day-accounted [[:operator-day {:day (:day e) :at (:at e) :row (:row e)}]]

      (throw (ex-info (str "no translation for event kind " k) {:event k})))))

;; ── one command's transaction ────────────────────────────────────────────────

(defn- without-inbox
  "State `s` as a provision outcome is compared by: its inbox, and the attempt an outcome closes,
   set aside."
  [s]
  (-> s (dissoc :inbox :inbox-seq)
      (update :units (fn [us] (update-vals (or us {}) #(update % :session dissoc :attempt))))))

(def ^:private accounting-kinds #{:job-accounted :job-metered :session-accounted})

(defn- cascade
  "The events of a command that `step` added to what `decide` answered by cancelling the client
   Jobs whose Owner it ended (`domain/owner-ended-events`), given the stream's state `s0` before
   the command: the longest end of its events, short of the accounting, that is that cascade of
   the rest. Empty when no end of them is — a command committed before the cascade existed."
  [s0 events]
  (let [es (vec (remove #(accounting-kinds (:event %)) events))
        ;; only an end of owner-ended cancellations can be one
        from (- (count es) (count (take-while #(and (= :job-ended (:event %)) (= {:reason :owner-ended} (:detail %)))
                                              (rseq es))))]
    (or (some (fn [p] (let [tail (subvec es p)]
                        (when (= tail (vec (domain/owner-ended-events s0 (subvec es 0 p))))
                          (set tail))))
              ;; the longest such end: within a cascade, its own end is the cascade of what is before
              ;; it too
              (range from (count es)))
        #{})))

(defn- items-of [inbox] (frequencies (map #(dissoc % :id) (vals inbox))))

(defn- derived-here?
  "Whether event `e`, the `i`th of its command's `events`, is a fact derivable from the others —
   and so not written — given the stream's state `s` before it and `s'` after, the command's
   cascade `cascaded` (`cascade`) and the want the unit's last written outcome answered."
  [events i e s s' cascaded last-want]
  (or (contains? cascaded e)
      (case (:event e)
        ;; admitted by the command that opened or resumed it: nothing was requested
        :job-admitted (boolean (some #(and (#{:job-started :job-opened :job-resumed} (:event %))
                                           (= (:job %) (:job e)))
                                     (take i events)))
        ;; the same outcome again, for the same want, while the conductor has yet to hear the
        ;; first: it changed nothing but put a second copy of an unheard item in the inbox
        :provision-recorded (and (= (without-inbox s) (without-inbox s'))
                                 (= last-want (get-in s [:units (:unit e) :session :attempt :want]))
                                 (let [had (items-of (:inbox s))]
                                   (every? had (keys (items-of (apply dissoc (:inbox s') (keys (:inbox s))))))))
        false)))

(defn- rebase-merged!
  "Refuse a rebase event of `events` that no ledger entry of the same command records, since a
   rebase is written as its entry alone."
  [events]
  (doseq [r events :when (#{:rebase-recorded :rebase-failure-recorded} (:event r))]
    (let [kind ({:rebase-recorded :rebased :rebase-failure-recorded :rebase-failed} (:event r))]
      (when-not (some #(and (= :entry-appended (:event %)) (= kind (get-in % [:row :kind]))
                            (let [m (body-map (:content %))] (and (= (:unit r) (:unit m)) (= (:onto r) (:onto m)))))
                      events)
        (throw (ex-info "a rebase with no entry of its command recording it" {:event r}))))))

(def ^:private item-kinds
  "Every kind of item the old fold put in an inbox (`nido.core.domain/hear-later`)."
  ["arrival" "ask-answered" "blocker-answered" "chat" "hand-over" "job-asked" "job-ended"
   "landing-granted" "main-moved" "notice" "session-failed" "unit-merged" "unit-ready"
   "unit-released" "unknown" "watch-fired" "woken"])

(defn- minted-ids
  "The ids of the items folding one event put in the inbox, from state `s` before it to `s'`
   after, in the order the fold numbered them: looked up by number, never by walking the inbox,
   which an unheard loop of failures grows to tens of thousands of items."
  [s s']
  (let [inbox (:inbox s')]
    (vec
     (for [n (range (inc (:inbox-seq s 0)) (inc (:inbox-seq s' 0)))]
       (or (some #(get inbox (str "#" n " " %)) item-kinds)
           (throw (ex-info "an inbox item of a kind the translation does not know" {:seq n})))))))

(defn- new-id
  "The id the item `item` (old id `old`) minted by row `i` of transaction `tx` is heard by: named
   by its row and kind, and — since one row can end several Jobs at once, in an order the old fold
   chose — by its Job; an item no Job tells apart from another of its row by `k`, its ordinal
   among those."
  [tx i k {:keys [job]} old]
  (str "#" tx "." i (when (pos? k) (str "." k)) (subs old (str/index-of old " ")) (when job (str " " job))))

(defn ^{:malli/schema [:=> [:cat :map :string :int [:sequential :map] :any] :map]}
  translate
  "The transaction command `events` of stream `ws` is written as at position `tx`, and the
   translation's context after it: {:ctx :rows [[relation row] …] :dropped {kind n}}. `ctx` holds
   each stream's folded state (:states) and its old inbox ids' new ones (:ids); `put` stores a
   blob's value and answers its digest."
  [ctx ws tx events put]
  (rebase-merged! events)
  (let [accounted (some #(when (= :session-accounted (:event %)) (:row %)) events)
        cascaded (cascade (get-in ctx [:states ws] domain/empty-state) events)]
    (loop [es (map-indexed vector events)
           s (get-in ctx [:states ws] domain/empty-state)
           ids (get-in ctx [:ids ws] {})
           wants (get-in ctx [:wants ws] {})
           rows [] minted-at {} dropped {}]
      (if-let [[i e] (first es)]
        (let [s' (domain/evolve s e)
              derived? (derived-here? events i e s s' cascaded (get wants (:unit e)))
              ;; a Job hears the items by the names their rows give them
              hears (when (= :job-started (:event e)) (:hears e))
              e-row (cond-> e hears (assoc :hears (vec (keep ids hears))))
              unnamed (when (sequential? hears)
                        (frequencies (map #(keyword "hears-unnamed" (if-let [i (str/index-of (str %) " ")] (subs % (inc i)) "unknown"))
                                         (remove ids hears))))
              out (when-not derived? (event-rows s s' e-row put))
              out (if (and accounted (= :session-down (:event e)))
                    (mapv (fn [[r row]] [r (assoc row :measured (cond-> (select-keys accounted [:conversations :usage])
                                                                     (:running-ms accounted) (assoc :up-ms (:running-ms accounted))))])
                          out)
                    out)
              base (count rows)
              rows' (into rows (map (fn [[r row]] [r (prune row)])) out)
              ;; items this event put in the inbox, each named by the row it was heard from: its
              ;; own first row, or the last row written before it for a fact not written
              minted (minted-ids s s')
              src (cond (seq out) base (pos? (count rows)) (dec (count rows)))
              [ids minted-at] (reduce (fn [[ids at] {old :id :as item}]
                                        (cond (nil? src) [ids at]
                                              (:job item) [(assoc ids old (new-id tx src 0 item old)) at]
                                              :else (let [k (get at src 0)]
                                                      [(assoc ids old (new-id tx src k item old)) (assoc at src (inc k))])))
                                      [ids minted-at] minted)]
          (recur (rest es) s' ids
                 ;; the want each unit's last written outcome answered
                 (cond-> wants (and (= :provision-recorded (:event e)) (seq out))
                   (assoc (:unit e) (get-in s [:units (:unit e) :session :attempt :want])))
                 rows' minted-at
                 (cond-> dropped
                   (empty? out) (update (:event e) (fnil inc 0))
                   ;; ids heard that no row names — the stream never held an item by that id
                   ;; (the old fold ignored hearing it too) or its event was not written — by kind
                   (seq unnamed) (as-> d (merge-with + d unnamed)))))
        {:ctx (-> ctx (assoc-in [:states ws] s) (assoc-in [:ids ws] ids) (assoc-in [:wants ws] wants))
         :rows rows
         :dropped dropped}))))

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
                                     ["nido/core/migrate.clj" "nido/core/vocab.clj" "nido/core/domain.clj"
                                      "nido/core/store.clj" "nido/core/legacy-names.edn"
                                      "nido/platform/clutch.clj"]))
                     "UTF-8")))

(def ^:private own-files
  "What a run writes into its target, and all `:fresh` removes from it: the target may be the
   core's own directory, which holds the live store beside them."
  ;; in the order removed: the run file first, and the log's WAL before the log, so a WAL never
  ;; outlives the database it belongs to
  ["migrate.edn" ".migrate.edn.tmp" "murmur.db-wal" "murmur.db-shm" "murmur.db" "blobs" "control.edn"
   ".control.edn.tmp" "migrate-report.edn"])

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

(defn- finish! [to t home] (spit-durably! (run-file to) (pr-str {:translator t :home home :finished? true})))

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
        _ (when fresh (remove-own! to))
        {:keys [home rehome]} (reading from to home rehome)
        v (vocabulary)
        t (translator)
        _ (begin! to t home)
        blobs (blob/directory (str to "/blobs") {:root (str (.getParentFile to)) :bulk true})
        log (mlog/open (str to "/murmur.db") v {:blobs blobs :bulk true})
        done (try (last-written log) (catch Exception e (mlog/close! log) (throw e)))
        resume (:src-pos done 0)
        src (store/open-reader (str from))
        t0 (System/currentTimeMillis)
        seen (java.util.HashSet.)
        report (volatile! {:commands 0 :written 0 :empty 0 :rows {} :dropped {} :blobs 0 :blob-bytes 0})
        state (volatile! {:ctx {} :tx 0 :pending nil :last-cmd nil :checked? (nil? done)})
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
                         (translate ctx ws next-tx (mapv :event events) (if write? put-live put-dry))]
                     (vswap! report update :commands inc)
                     (when write?
                       (vswap! report update :dropped #(merge-with + % dropped)))
                     (if (empty? rows)
                       (do (vswap! state assoc :ctx ctx' :pending nil)
                           (when write? (vswap! report update :empty inc)))
                       (do
                         (when write?
                           (let [at (some->> events (keep (comp :at :event)) (filter int?) seq (apply max))
                                 changes (conj (vec (map-indexed (fn [i [rel row]]
                                                                   {:op :assert :rel rel :key [ws next-tx i]
                                                                    :row (assoc row :ws ws :tx next-tx :i i :f rel)})
                                                                 rows))
                                               {:op :assert :rel :tx-meta :key [cmd]
                                                :row (prune {:cmd cmd :tx next-tx :ws ws :at at :src-pos src-pos})})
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
      (binding [*home* {:home home :rehome rehome}]
        (store/scan src 0
                    (fn [_ {:keys [pos ws cmd-key] :as ev}]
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
          (finish! to t home))))))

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
                                                (get-in u [:session :cwd]) (update-in [:session :cwd] kept)
                                                (get-in u [:session :writable]) (update-in [:session :writable] #(mapv kept %))))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]} verify
  "Compare every stream's state folded from the log under `to` (`nido.core.fold`, blobs read
   whole) with the state the events of `from` fold to (`domain/evolve`), once what the rulings
   change is taken out of both (`comparable`), paths read under the home and rehomer the
   translation used (`reading`; by default the home its run recorded). Answers {:streams n :differ {ws [old new]}}, the differences as
   `clojure.data/diff` gives them; a translation that holds differs nowhere."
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
    (binding [*home* (reading from to (or home (:home (read-run to))) rehome)
              fold/*fetch* (fn [d] (vocab/blob-value (or (blob/fetch bs d)
                                                         (throw (ex-info "a blob the log names is not held" {:digest d})))))]
      {:streams (count wss)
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
    "verify" (let [{:keys [from to]} (parse-args args)
                   {:keys [streams differ]} (verify {:from from :to to})]
               (doseq [[ws d] differ] (println ws) (pprint/pprint d))
               (println "verify ·" streams "streams," (count differ) "differ")
               (shutdown-agents)
               (System/exit (if (seq differ) 1 0)))
    (do (println "usage: run :from <core.db> :to <dir> [:home <dir>] [:fresh true]   (a given :home is not rebased onto)")
        (println "       verify :from <core.db> :to <dir>")
        (System/exit 2))))
