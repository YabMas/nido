(ns nido.coordinator.record.records
  "Records the core holds for a run and in a journal: one polymorphic shape, `{:kind k …}`, whose
   kinds are the ledger's own event kinds — a record of kind k holds exactly what a ledger entry of
   kind k holds, `:kind` in the place of the entry's `:format`. So the one schema registry there is
   (`nido.coordinator.report/event-schemas`) checks both, a reader renders a record as it renders
   an entry, and nothing grows a field per kind.

   A run holds what it did, appended while its unit is open; its key is the turn's
   `NIDO_CORE_WORK`. A journal holds what outlives any one run, named per project. Every append is
   checked against the kind's write schema here, before the core sees it, and names the record seq
   its author read: a journal append that decides from what it read retries on a stale refusal by
   reading and deciding again, so two authors racing are ordered by the core's writer.

   Every record carries `:at`, when its author appended it, beside the core's `:seq` — both are
   the store's, never the kind's, so neither is in its schema. So is `:from`, which only an
   archived record carries: what autonomous work recorded before runs held it, on a workstream the
   fire minted, is kept in an archive journal of that workstream's own, each record as it was
   written with `:from {:holder <that workstream> :seq <its seq there> :ref <the ref the fire
   minted it by>}`. A holder is a run or such a workstream, and `holders` reads both as one shape."
  (:require
   [clojure.edn :as edn]
   [clojure.walk :as walk]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.report :as report]
   [nido.core.client :as client]))

(defn- ^{:malli/schema [:=> [:cat :map] :map]} ->event
  "Record `r` as the ledger event of its kind: `:format` for `:kind`, without its `:seq`, `:at` and
   `:from`."
  [r]
  (-> r (dissoc :kind :seq :at :from) (assoc :format (:kind r))))

(defn ^{:malli/schema [:=> [:cat :map] :map]} ->record
  "Ledger event `e` (`:format`-tagged, as written) as a record."
  [e]
  (-> e (dissoc :format) (assoc :kind (:format e))))

(defn- ^{:malli/schema [:=> [:cat :map] [:maybe :map]]} parse
  "Record `r` read against its kind's read contract, as `report/parse-event` reads an entry, with
   its `:seq`, `:at` and `:from`; nil when it does not read — a record of a kind this reader is too
   old or too new for. `:at` is absent on a record appended before records carried it."
  [r]
  (try (some-> (report/parse-event (:kind r) (->event r)) ->record (assoc :seq (:seq r))
               (cond-> (:at r) (assoc :at (:at r))
                       (:from r) (assoc :from (:from r))))
       (catch Exception _ nil)))

(defn- ^{:malli/schema [:=> [:cat :map] :map]} checked
  "Record `r` when it satisfies its kind's write contract; throws `report/validate-event`'s
   explanation otherwise."
  [r]
  (report/validate-event (:kind r) (->event r))
  r)

(defn- stamped [r] (assoc (checked r) :at (clock/now-iso)))

(defn ^{:malli/schema [:=> [:cat :any :string] :string]} journal
  "The core key of `project`'s journal named `jname`."
  [project jname]
  (client/journal-key project jname))

(defn ^{:malli/schema [:=> [:cat :any] :any]} awaiting-core-restart
  "Call `f` with every core read and append made inside it waiting out a core restart rather than
   throwing on it (`nido.core.client/awaiting-restart`)."
  [f]
  (client/awaiting-restart f))

(defn ^{:malli/schema [:=> [:cat :string] [:vector :map]]} of
  "The records of the run or journal `k`, in append order, each parsed (`parse`); those that do not
   read are left out. Throws when the core is unreachable."
  [k]
  (into [] (keep parse) (client/value! (client/records k) :records)))

(def ^:private ^:dynamic *request-read*
  "Atom of what one request read has read — `[core project]` → a delay of that project's runs —
   for the extent of one `with-request-read` call, or nil outside one.

   Scoped, never global: runs are live, and a runs value outliving the request it was read for
   is a page that shows a decision made in another tab only once something invalidates it.
   Nothing live is kept between requests."
  nil)

(defn ^{:malli/schema [:=> [:cat :any] :any]} with-request-read
  "Call `f` with one request read open across it: every `runs` (and so every `holders`) of a
   project inside it answers from one read of that project's runs, so the derivations of one
   render — proposals, improvement holds, session recovery — see one moment of them. Nested
   calls share the outer read. Open it around a read-only render: a run appended inside it is not
   seen by a later read inside it."
  [f]
  (if *request-read*
    (f)
    (binding [*request-read* (atom {})] (f))))

(defn- runs-read
  "`project`'s run summaries, each with its records. The summaries are read FIRST: records read
   after them hold at least what each summary had seen, so a summary that says a run is done is
   never paired with records from before it finished."
  [project]
  (let [summaries (client/value! (client/units-of-work project) :units-of-work)
        held      (client/value! (client/prefix-records (client/unit-of-work-key project "")) :streams)]
    (->> summaries
         (mapv (fn [[id sm]]
                 (let [k (client/unit-of-work-key project id)]
                   ;; the core names a run's identity :unit-of-work; its readers here read it as :run
                   (assoc (dissoc sm :records :unit-of-work) :run (:unit-of-work sm) :id id :key k
                          :records (into [] (keep parse) (get held k)))))))))

(defn- once-in
  "Deref the delay atom `a` holds at `k`, putting one there that calls `read` when there is none,
   so concurrent asks read once. A read that throws is not kept: the next ask reads again."
  [a k read]
  (let [d (get (swap! a update k #(or % (delay (read)))) k)]
    (try @d
         (catch Throwable t
           (swap! a (fn [m] (if (identical? d (get m k)) (dissoc m k) m)))
           (throw t)))))

(defn ^{:malli/schema [:=> [:cat :any] [:vector :map]]} runs
  "Every run of `project`, each its core summary (`:run` its identity, `:status`, `:closed?`) with
   its records parsed under `:records`, its id under `:id` and its core key under `:key`. Inside
   `with-request-read`, the one read of them that request made. Throws when the core is
   unreachable."
  [project]
  (if-let [a *request-read*]
    (once-in a [(client/core-identity) (name project)] #(runs-read project))
    (runs-read project)))

(defn ^{:malli/schema [:=> [:cat :any] [:vector :map]]} run-work
  "Every run of `project` with its turns, read in two requests and without its records: each its
   id, its identity (`:run` — the trigger, when it was fired), its `:status` as its summary says,
   and its `:turns`, each turn's id and status as the core holds it — :running, :asked, or the
   outcome it ended with. A run's summary carries no turn. Throws when the core is unreachable."
  [project]
  (let [prefix (client/unit-of-work-key project "")
        summaries (client/value! (client/units-of-work project) :units-of-work)
        states (client/value! (client/states prefix) :states)]
    (vec (for [[id sm] (sort-by key summaries)]
           {:id id :run (:unit-of-work sm) :status (:status sm)
            :turns (->> (vals (:jobs (get states (str prefix id)))) (sort-by :id)
                        (mapv (fn [{:keys [id status]}] {:id id :status status})))}))))

(def ^{:doc "What precedes the holder in the name of an archive journal: `archive/<holder>`."}
  archive-name "archive")

(defn- archive-of [project holder] (journal project (str archive-name "/" holder)))

(defn- read-archive
  "The holders `project`'s archive journals keep, in one read, each read as a run over: its records
   under their seq on the workstream that held them, `:run` the ref it was minted by as its
   payload and its first record's time as its fire's. Oldest first."
  [project]
  (->> (client/value! (client/prefix-records (str (journal project archive-name) "/")) :streams)
       vals
       (keep (fn [held]
               (let [rs (into [] (keep parse) held)]
                 (when-let [{:keys [holder ref]} (:from (first rs))]
                   {:id holder :archived? true :status :done :closed? true
                    :run {:payload ref :fired-at (:at (first rs))}
                    :records (mapv #(-> % (assoc :seq (get-in % [:from :seq])) (dissoc :from)) rs)}))))
       (sort-by (juxt #(str (get-in % [:run :fired-at])) :id))
       vec))

(defonce ^:private held-archives
  (atom {}))

(defn- archived-holders
  "`read-archive` for `project`, asked of each core at most once per process: nothing but
   `archive!` writes an archive, and no runtime path calls it, so what was read stands until this
   process writes one — which drops what it holds for that project. Held per core, so a process
   that speaks to another core (a test's home) never answers from this one's."
  [project]
  (once-in held-archives [(client/core-identity) (name project)] #(read-archive project)))

(defn- drop-held-archive! [project]
  (swap! held-archives (fn [m] (into {} (remove #(= (name project) (second (key %)))) m))))

(defn ^{:malli/schema [:=> [:cat :any] [:vector :map]]} holders
  "Everything that holds autonomous work's records in `project`, as `runs` reads a run: the
   archived holders (`archive!`), each over and with no `:key`, then every run. A reader asking
   what that work did asks this, and never which of the two held it. The archive is read once per
   process and core, the runs as `runs` reads them — once per request inside `with-request-read`.
   Throws when the core is unreachable."
  [project]
  (into (archived-holders project) (runs project)))

(defn- outcome! [o]
  (when (client/unavailable? o) (client/value! o :records))
  o)

(defn ^{:malli/schema [:=> [:cat :string :map] :int]} append-to-run!
  "Append record `r` to run `unit-of-work-key`, answering its seq. Throws when it fails its kind's schema,
   when the run is over (`:unit-of-work-is-over` — its unit finished, and what it did is closed), or when
   another append keeps landing first."
  [unit-of-work-key r]
  (let [r (stamped r)]
   (loop [tries 5]
    (let [n (client/value! (client/record-count unit-of-work-key) :count)
          o (outcome! (client/append-record! unit-of-work-key (str "rec/" unit-of-work-key "/" (random-uuid)) r n))]
      (cond
        (:events o) (inc n)
        (and (= :stale (get-in o [:refused :reason])) (> tries 1)) (recur (dec tries))
        :else (throw (ex-info (str "run record refused: " (pr-str (:refused o (:error o))))
                              {:run unit-of-work-key :record (:kind r) :outcome o})))))))

(defn ^{:malli/schema [:=> [:cat :string :any] :any]} decide-and-append!
  "Append to journal `k` what `decide` makes of the journal's records as they stand, ordered against
   every other author. `decide` is called with the parsed records and answers
   `{:append r :then x}` — append `r`, then answer `x` — or `{:answer x}` to append nothing. When
   another author appended between the read and the append, the journal is read and `decide` asked
   again: what it decided from is never what it did not see. Throws when `r` fails its kind's
   schema or the core refuses otherwise."
  [k decide]
  (loop [tries 8]
    (let [raw (client/value! (client/records k) :records)
          d   (decide (into [] (keep parse) raw))]
      (if-not (contains? d :append)
        (:answer d)
        (let [o (outcome! (client/append-record! k (str "rec/" k "/" (random-uuid))
                                                 (stamped (:append d)) (count raw)))]
          (cond
            (:events o) (:then d)
            (and (= :stale (get-in o [:refused :reason])) (> tries 1)) (recur (dec tries))
            :else (throw (ex-info (str "journal record refused: " (pr-str (:refused o (:error o))))
                                  {:journal k :record (:kind (:append d)) :outcome o}))))))))

(defn ^{:malli/schema [:=> [:cat :any [:sequential :map]] :int]} archive!
  "Append `rs` — records as their holders wrote them, each with `:at` and `:from {:holder :seq
   :ref}`, each holder's in its order — to their holders' archive journals in `project`. Each is
   checked against its kind's read contract, not its write one: it was writable when it was
   written. Re-runnable: a holder's records its journal already holds, in the same order, are not
   appended again. Answers how many it appended; throws before appending anything when a record
   does not read, and on the first append the core refuses or a journal that disagrees with `rs`."
  [project rs]
  (doseq [r rs]
    (when-not (and (:from r) (:at r) (parse r))
      (throw (ex-info "an archived record must read and say where it was written" {:record r}))))
  ;; What this process holds of the archive is dropped on both sides of the write: a read made
  ;; while it was being written may hold it half-written.
  (drop-held-archive! project)
  (try
    (reduce
     (fn [total [holder hrs]]
       (let [k    (archive-of project holder)
             held (client/value! (client/records k) :records)]
         (when-not (= (map #(get-in % [:from :seq]) held)
                      (map #(get-in % [:from :seq]) (take (count held) hrs)))
           (throw (ex-info "an archive journal holds records other than these" {:journal k})))
         (+ total
            (reduce (fn [n r]
                      (let [o (outcome! (client/append-record! k (str "rec/" k "/" (get-in r [:from :seq])) r n))]
                        (if (:events o)
                          (inc n)
                          (throw (ex-info (str "archive record refused: " (pr-str (:refused o (:error o))))
                                          {:journal k :from (:from r) :outcome o})))))
                    (count held) (drop (count held) hrs))
            (- (count held)))))
     0
     (map (juxt #(get-in (first %) [:from :holder]) identity)
          (partition-by #(get-in % [:from :holder]) rs)))
    (finally (drop-held-archive! project))))

;; ── loops: a review loop's stream ────────────────────────────────────────────
;;
;; A loop's records are the events it emits, each under its event's name as `:kind`. They are not
;; ledger events, so no ledger schema checks them: the loop that emits them is their one writer,
;; and the review report is what folds them.

(defn ^{:malli/schema [:=> [:cat :any :string] :string]} loop-key
  "The core key of review loop `run-id` of `project`."
  [project run-id]
  (client/loop-key project run-id))

(defn- refused! [what k o]
  (when (client/unavailable? o) (client/value! o :events))
  (when-not (:events o)
    (throw (ex-info (str what " refused: " (pr-str (:refused o (:error o))))
                    {:loop k :outcome o})))
  o)

(defn ^{:malli/schema [:=> [:cat :any :string :map] :string]} open-loop!
  "Open review loop `run-id`'s stream in `project`, naming its workstream `:ws` (a core workstream
   key), `:kind`, `:target`, `:started-at` and its process `:pid`, and answer its key. Throws when
   the core refuses — a stream of that name already opened, a loop naming no workstream — or
   cannot be reached."
  [project run-id {:keys [ws kind target started-at pid]}]
  (let [k (loop-key project run-id)]
    (refused! "loop open" k
              (client/command! k (str "open/" k)
                               {:command :open-loop
                                :loop (cond-> {:id run-id :project (name project) :ws ws
                                               :kind kind :target target}
                                        started-at (assoc :started-at started-at)
                                        pid        (assoc :pid pid))}))
    k))

(defn ^{:malli/schema [:=> [:cat :string :keyword [:maybe :string] [:? [:maybe :int]]] :any]} end-loop!
  "End loop stream `k` with terminal `status` at `at`, having run `rounds` rounds. A stream
   already ended is left as it is."
  [k status at & [rounds]]
  (let [o (client/command! k (str "end/" k) (cond-> {:command :end-loop :status status :at at}
                                              rounds (assoc :rounds rounds)))]
    (if (= :loop-is-over (get-in o [:refused :reason])) o (refused! "loop end" k o))))

(defn ^{:malli/schema [:=> [:cat :string [:? :map]] [:vector :map]]} loop-records
  "The records of loop stream `k`, oldest first, each with its `:seq`; `opts` narrows them as
   `client/records` does. Throws when the core is unreachable."
  ([k] (loop-records k {}))
  ([k opts] (client/value! (client/records k opts) :records)))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :map]]} loop-of
  "Loop stream `k`'s summary — identity under :loop, :status (:running until it ends),
   :record-count, :record-newest — or nil when no such loop was opened. Throws when the core is
   unreachable."
  [k]
  (let [st (client/value! (client/state k) :state)]
    (when (:loop st)
      (cond-> {:loop (:loop st) :status (get-in st [:loop-end :status] :running)
               :closed? (some? (:loop-end st))
               :record-count (or (:record-count st) 0)
               :record-newest (:record-newest st {})}
        (get-in st [:loop-end :at]) (assoc :ended-at (get-in st [:loop-end :at]))
        (get-in st [:loop-end :rounds]) (assoc :rounds (get-in st [:loop-end :rounds]))))))

(defn ^{:malli/schema [:=> [:cat :string :keyword] [:maybe :map]]} newest-record
  "Loop stream `k`'s newest record of `kind`, or nil when it holds none. Throws when the core is
   unreachable."
  [k kind]
  (when-let [n (get-in (loop-of k) [:record-newest kind])]
    (first (loop-records k {:from n :to n}))))

(defn ^{:malli/schema [:=> [:cat :any] [:map-of :string :map]]} loops
  "Every review loop of `project`, by run id, each its core summary. Throws when the core is
   unreachable."
  [project]
  (client/value! (client/loops project) :loops))

(defn ^{:malli/schema [:=> [:cat] [:map-of :string :map]]} all-loops
  "Every review loop the core holds, whatever its project, by core key, each its summary. Throws
   when the core is unreachable."
  []
  (let [ps (->> (client/value! (client/workstreams) :workstreams)
                (filter client/loop-key?)
                (map #(second (re-find #"^loop:([^/]+)/" %)))
                distinct)]
    (into {} (for [p ps, [id sm] (loops p)] [(loop-key p id) sm]))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe [:tuple :string :map]]]} loop-of-run
  "The loop stream whose run is `run-id`, whatever its project, as [core-key summary], or nil
   when the core holds none. Throws when the core is unreachable."
  [run-id]
  (some (fn [[k sm]] (when (= run-id (get-in sm [:loop :id])) [k sm])) (all-loops)))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe [:tuple :string [:vector :map]]]]} within-run
  "Run `run-id` when it ran inside another review loop — a baseline re-survey inside a design
   review, which opens no stream of its own — as [the enclosing loop's core key, the events it
   emitted there, oldest first], or nil when no loop holds a `:within-run` record naming it. One
   request over every loop's `:within-run` records. Throws when the core is unreachable."
  [run-id]
  (some (fn [[k rs]]
          (when-let [mine (seq (filter #(= run-id (str (:run-id %))) rs))]
            [k (mapv :record (sort-by :seq mine))]))
        (client/value! (client/prefix-records client/loop-prefix {:kinds [:within-run]}) :streams)))

(defn ^{:malli/schema [:=> [:cat :string] :string]} report-command
  "The command that prints loop `run-id`'s report as JSON — what a reader is pointed at, in place
   of a file."
  [run-id]
  (str "bb nido:runs:show " run-id " :json true"))

(defn ^{:malli/schema [:=> [:cat :any :string] [:maybe :map]]} sealed-report
  "The report loop `run-id` of `project` was sealed with — the :report-final record its stream
   ends with, as a reader outside the loop's process holds it — or nil when its stream holds
   none. Throws when the core is unreachable."
  [project run-id]
  (:report (newest-record (loop-key project run-id) :report-final)))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :string]]} entry-loop-id
  "The loop a ledger entry names: its :run-id, or, for an entry written before entries named
   their loop, the run directory its :report-path names — read off the name, never off the
   file. nil when it names neither."
  [{:keys [run-id report-path]}]
  (or (some-> run-id str not-empty)
      (some->> report-path str (re-find #"/runs/([^/]+)/report\.json$") second)))

(defn ^{:malli/schema [:=> [:cat :any :string :map [:sequential :map] :keyword [:maybe :string] [:? [:maybe :int]]] :keyword]}
  import-loop!
  "Bring a loop run before loops were streams into the core whole — opened as `ident` ({:ws? :kind
   :target :started-at}), holding `rs` in order, ended with `status` at `at` — in one commit.
   Answers :imported, or :present when the core already holds a loop of that run id. Throws when
   the core refuses otherwise or cannot be reached."
  [project run-id ident rs status at & [rounds]]
  (let [k (loop-key project run-id)
        o (client/command! k (str "import/" k "/" (random-uuid))
                           (cond-> {:command :import-loop
                                    :loop (assoc (select-keys ident [:ws :kind :target :started-at])
                                                 :id run-id :project (name project))
                                    :records (vec rs) :status status :at at}
                             rounds (assoc :rounds rounds)))]
    (cond
      (:events o) :imported
      (#{:stream-not-empty :not-a-loop-command} (get-in o [:refused :reason])) :present
      :else (do (refused! "loop import" k o) :imported))))

(defn- ^{:malli/schema [:=> [:cat :any] :boolean]} reads-back?
  [x]
  (try (= x (edn/read-string (pr-str x))) (catch Exception _ false)))

(defn- ^{:malli/schema [:=> [:cat :any] :any]} wire-safe
  "`x` as EDN the core can read back: collections, strings, numbers, booleans and nil pass, a
   record becomes the map it holds, and anything else is kept as its string — an Instant, a
   Throwable, and a keyword or symbol whose printed form does not read back as itself, a keyword
   without its colon: `(keyword \"a b\")`, or the key JSON keywordizes from \":goal-served\",
   which prints as `::goal-served`. The core refuses a request line it cannot read, and refuses it
   the same way on every resend."
  [x]
  (walk/postwalk
   (fn [v]
     (cond
       (record? v) (into {} v)
       (or (nil? v) (string? v) (number? v) (boolean? v)
           (coll? v) (map-entry? v)) v
       (and (or (keyword? v) (symbol? v)) (reads-back? v)) v
       (keyword? v) (subs (str v) 1)
       :else (str v)))
   x))

(def ^:dynamic *append-retry-ms*
  "How long a loop's appender keeps retrying one record the core does not answer — long enough to
   outlast the core's restart onto a landing."
  180000)

(defn ^{:malli/schema [:=> [:cat :string] :map]} loop-appender
  "An ordered appender for loop stream `k`, which this process alone writes:
   `{:append! (fn [record]) :flush! (fn [timeout-ms]) :close! (fn [])}`. `append!` queues and
   returns; one thread commits the records in order, each after the seq the last one was given,
   and retries one the core cannot answer — no core, or no outcome in time — for up to
   `*append-retry-ms*`, under the key and seq it
   was first sent with — a key the record was given when it was queued, shared with no other
   record however many writers the stream has — so a commit whose reply was lost is answered, not
   made twice — a loop outlives the
   core's restarts, and dropping what it emitted meanwhile would leave its stream short. `flush!`
   waits until every queued record is committed or the timeout passes, answering whether every
   record appended so far is committed — false when the queue did not drain in time or any record
   was not kept. That answer is what a stream may be ended on: an end sent on a false one could
   commit ahead of a record still queued, or close a stream missing one. Each record is queued
   `wire-safe`. A record the core refused, or answered any other error, is reported once on stderr
   and skipped at once: the worker is the stream's only one, so a refusal retried until the
   deadline holds back every record queued after it."
  [k]
  (let [q       (java.util.concurrent.LinkedBlockingQueue.)
        pending (atom 0)
        kept    (atom true)
        n       (atom nil)
        stop    (Object.)
        ;; A command's identity is the record's own, minted when it was queued — never the seq it
        ;; is sent after, which another writer of the stream could send a different record under
        ;; and have the core answer one with the other's outcome. `attempt` moves on only once the
        ;; core has answered an attempt with a refusal, so a resent attempt keeps its key.
        commit! (fn [[id r]]
                  (let [deadline (+ (System/currentTimeMillis) *append-retry-ms*)
                        attempt  (atom 0)]
                    (loop []
                      (when (nil? @n)
                        (let [c (client/record-count k)]
                          (when-not (client/unavailable? c) (reset! n (:count c)))))
                      (let [o (when @n (client/command! k (str "rec/" k "/" id "/" @attempt)
                                                        {:command :append-record :record r :after @n}))]
                        (cond
                          (:events o) (swap! n inc)
                          (= :stale (get-in o [:refused :reason])) (do (reset! n nil) (swap! attempt inc) (recur))
                          (and (or (nil? o) (client/unavailable? o) (= :timeout (:error o)))
                               (< (System/currentTimeMillis) deadline))
                          ;; Resent under the key and seq it was first sent with: a commit whose
                          ;; reply was lost answers its outcome again, rather than the record
                          ;; committing a second time under the next seq.
                          (do (Thread/sleep 1000) (recur))
                          :else (do (reset! n nil)
                                    (reset! kept false)
                                    (binding [*out* *err*]
                                      (println "nido: loop record not kept on" k "-"
                                               (pr-str (or (:refused o) (:error o) (:unavailable o)))))))))))
        worker  (doto (Thread. ^Runnable
                       (fn []
                         (loop []
                           (let [r (.take q)]
                             (when-not (identical? r stop)
                               (try (commit! r)
                                    (catch Throwable t
                                      ;; Its outcome unknown: the next record reads the count
                                      ;; again rather than taking this one's key and seq.
                                      (reset! n nil)
                                      (reset! kept false)
                                      (binding [*out* *err*]
                                        (println "nido: loop record not kept on" k "-" (.getMessage t))))
                                    (finally (swap! pending dec)))
                               (recur))))))
                  (.setDaemon true)
                  (.start))]
    {:append! (fn [r] (swap! pending inc) (.put q [(str (random-uuid)) (wire-safe r)]) nil)
     :flush!  (fn [timeout-ms]
                (let [until (+ (System/currentTimeMillis) timeout-ms)]
                  (loop []
                    (cond (zero? @pending) @kept
                          (> (System/currentTimeMillis) until) false
                          :else (do (Thread/sleep 20) (recur))))))
     :close!  (fn [] (.put q stop) (.join worker 5000) nil)}))

(defn ^{:malli/schema [:=> [:cat :string [:sequential :map] [:? :int]] :boolean]} append-loop!
  "Append `rs` to loop stream `k` in order, now, from a process that is not the loop's own — the
   settling of a loop that died. Answers whether every one was committed within `timeout-ms`
   (30 s by default) — `flush!`'s answer, which a caller ends the stream on."
  ([k rs] (append-loop! k rs 30000))
  ([k rs timeout-ms]
   (let [{:keys [append! flush! close!]} (loop-appender k)]
     (try (run! append! rs)
          (flush! timeout-ms)
          (finally (close!))))))
