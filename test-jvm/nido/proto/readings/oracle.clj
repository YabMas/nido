(ns nido.proto.readings.oracle
  "Today's readings, computed by today's functions over a copy of a clutch's log, as the bench's
   oracle.

   The copy is opened by `nido.core.store/open-reader`, with the log's reads capped at a position
   to read the store as it stood there. Each workstream's readings are then computed with every
   core request answered from that whole store, as the core's read sessions answer it
   (`nido.core.feed/session`, `nido.core.api`): R3 reads across workstreams, so the oracle reads
   what today's functions read, everything included (R1 and R2 answered another stream's reads as
   nothing on both sides). Every request about another stream is recorded, by the reading that made
   it, as a cross-stream read — what a reading reads beyond its own group, which a relation must
   declare: the engine's groups answer an undeclared one as nothing, so one that matters is a
   disagreement. Every outside input they read (`replica/observed`) is recorded too, and read.

   The process answers every core request locally (`client/use-local!`) and its home is the
   copy's; nothing here reaches a daemon."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [nido.coordinator.lane.pipeline :as pl]
            [nido.coordinator.reading.card :as card]
            [nido.coordinator.record.activity :as claims]
            [nido.coordinator.record.drain :as dr]
            [nido.coordinator.source.start-failures :as start-failures]
            [nido.coordinator.view.activity :as act]
            [nido.coordinator.view.schedules :as schedules]
            [nido.coordinator.work :as work]
            [nido.core.api :as api]
            [nido.core.feed :as feed]
            [nido.coordinator.record.workstream :as ws]
            [nido.core.client :as client]
            [nido.core.domain :as d]
            [nido.core.local :as local]
            [nido.core.replica :as replica]
            [nido.core.store :as store]
            [nido.libraries.murmur.log :as mlog]
            [nido.coordinator.record.entry]
            [nido.platform.clutch :as clutch]
            [nido.platform.process :as proc]
            [nido.platform.project :as project]
            [nido.proto.readings.deep :as deep]
            [nido.proto.readings.group :as group]))

(defn- canonical [p] (.getCanonicalPath (io/file (str p))))

(defn- inside? [dir path]
  (let [d (canonical dir) p (canonical path)]
    (or (= d p) (str/starts-with? p (str d "/")))))

(defn live-dir
  "The live directory `path` lies inside, or nil when it lies inside none: ~/.nido, the machine
   directory (`clutch/machine-dir`), or any clutch's home the machine registers. A registry that
   does not read is answered as a live directory, never as none."
  [path]
  (let [homes (try (mapv :home (clutch/clutches)) (catch Exception e e))]
    (if (instance? Exception homes)
      (str "machine directory, whose clutch registry does not read (" (ex-message homes) ")")
      (some #(when (inside? % path) %)
            (concat [(str (System/getProperty "user.home") "/.nido") (clutch/machine-dir)] homes)))))

(defn refuse-live-home!
  "Throws, naming the live directory, unless `path` lies outside every live nido home — the bench
   reads only a copy."
  [path]
  (when-let [d (live-dir path)]
    (throw (ex-info (str "refusing to read " (canonical path) ": it lies inside the live " d
                         "; the readings bench reads only a copy (bb nido:bench:readings copy)")
                    {:refused :live-home :path (canonical path) :live d}))))

(defn open-at
  "The store at `path` (<home>/core/core.db) opened read-only as it stood at log position `pos`
   (nil: the whole log)."
  [path pos]
  (refuse-live-home! path)
  (if-not pos
    (store/open-reader path)
    (let [read-from mlog/read-from
          capped (fn
                   ([lg from] (filterv #(<= (:pos %) pos) (read-from lg from)))
                   ([lg from opts] (filterv #(<= (:pos %) pos) (read-from lg from opts))))]
      (with-redefs [mlog/read-from capped]
        (store/open-reader path)))))

(defn workstream-keys
  "The keys of the store's workstreams: `<project>/<ws-id>` streams whose state holds an identity
   and is not discarded — what `ws/read-ws` answers a record for."
  [s]
  (vec (for [k (store/workstreams s)
             :when (and (str/includes? k "/") (not (str/includes? k ":")))
             :let [st (store/state s k)]
             :when (and (:identity st) (not (:discarded? st)))]
         k)))

(defn- split-key [k]
  (let [i (.indexOf ^String k "/")] [(keyword (subs k 0 i)) (subs k (inc i))]))

(def ^:private own-ops #{:state :stamp :entries})

(defn- reset-local! []
  (reset! @#'local/cores {})
  (reset! @#'replica/copies {})
  nil)

(defn whole-answer
  "A core answer for every request, read from store `s` as the core's read sessions answer it."
  [s]
  (let [session (atom (feed/session nil s))]
    (fn [req] (#'api/read-answer session req))))

(defn- empty-entry-caches!
  "Today's entry caches are the process's, keyed by home, stream and seq: emptied, so every text a
   workstream's readings read comes from the store (paths resolved), never from what the engine's
   group functions fetched raw by digest."
  []
  (run! #(reset! % {}) [@#'nido.coordinator.record.entry/texts @#'nido.coordinator.record.entry/parsed-cache]))

(defn- answered-by
  "Call `f` with every core request answered by `answer`, every one not about stream `k` recorded
   into `reads` with the reading `reading` names (`group/named`), and every outside input read
   recorded too."
  [answer k reads reading f]
  (let [observed replica/observed]
    (with-redefs-fn
      (merge (deep/askers)
             {#'local/answer (fn [req]
                               (when-not (and (= k (:ws req)) (own-ops (:op req)))
                                 (swap! reads conj (assoc (group/named @reading req) :reading @reading)))
                               (answer req))
              #'replica/observed (fn [kk]
                                   (swap! reads conj (assoc (group/named @reading {:op :observed :what kk})
                                                            :reading @reading))
                                   (observed kk))})
      f)))

(defn readings
  "Today's readings of workstream `k` on the store `s`, every core request answered by `answer`
   (`whole-answer`): {:readings {…} :undeclared [request …] :threw {reading message} :context {…}} —
   :undeclared every read about another stream or outside the core, by reading; :context what the
   bench's classes read of the store beside the readings.

   The recipe binding is read from the copy's log (`ws/recipe-binding` over its :recipe-bound
   facts), as the engine reads it. A copy taken before the writer recorded bindings holds none, so
   every workstream is bound to nothing and unplaceable on both sides: their agreement then compares
   like with like, and says nothing of placement under a binding."
  [s answer k]
  (let [[project ws-id] (split-key k)
        st (store/state s k)
        reads (atom [])
        threw (atom {})
        reading (volatile! nil)
        try* (fn [what f]
               (vreset! reading what)
               (try (f) (catch Throwable t (swap! threw assoc what (str (class t) ": " (ex-message t))) ::threw)
                    (finally (vreset! reading nil))))]
    (reset-local!)
    (empty-entry-caches!)
    (answered-by answer k reads reading
     (fn []
      (let [w (ws/read-ws project ws-id)
            drain? (and w (dr/drain? w))
            slice? (and w (dr/slice? w))]
        {:readings
         {:activation (try* :activation #(ws/activation w))
          :pause-seq (try* :pause #(:seq (ws/pause w)))
          :closure (try* :closure #(ws/closure w))
          :open-asks (try* :open-asks #(not-empty (vec (sort (map :id (d/awaiting-person st))))))
          :owed-blocker (try* :owed-blocker #(pl/owed-blocker project ws-id))
          :unspent-grants (try* :unspent-grants #(not-empty (ws/unspent-grants project ws-id)))
          ;; each entry with the digest of its content, as the store's log holds it
          :ledger (let [digests (get-in @(:db s) [:entries (@#'store/current-key k)])]
                    (not-empty (mapv #(-> % (dissoc :ws) (assoc :content-digest (get digests (:seq %))))
                                     (:ledger st))))
          ;; R2
          :standing (try* :standing #(not-empty (deep/standing-of project ws-id)))
          :pipeline-of (try* :pipeline-of #(pl/of project ws-id))
          :pipeline-status (try* :pipeline-status #(pl/status project ws-id))
          :board-row (try* :board-row #(deep/entry-of project ws-id))
          ;; R3
          :binding (try* :binding #(ws/recipe-binding project ws-id))
          :slice-of (try* :slice-of #(when slice? (some->> (dr/drain-of w) (str (name project) "/"))))
          :slice-position (try* :slice-position #(when slice? (dr/slice-position project w)))
          :drain-position (try* :drain-position #(when drain? (dr/drain-position project w)))
          :drain-mode (try* :drain-mode #(when drain? (dr/autonomy w)))
          :open-slice (try* :open-slice #(when (#'work/open-slice? project ws-id) true))
          :landed (try* :landed #(when (ws/stands-landed? project ws-id) true))
          :claim-progress (try* :claim-progress #(:progress (#'act/with-progress project (claims/read-live project ws-id))))
          :rebases-owed (try* :rebases-owed #(not-empty (vec (sort-by :unit (d/rebases-owed st)))))
          :claim-held (try* :claim-held #(some-> (:review-claim st) (select-keys [:loop])))}
         :context {:mains (:mains st) :units (:units st) :queued-landing (:queued-landing st)
                   :closed? (boolean (:closed? st))
                   :review-claim (:review-claim st)}
         :undeclared (vec (distinct @reads))
         :threw @threw})))))

(defn project-gates
  "Today's Needs you cards of every project the store holds workstreams of, by workstream key:
   `work/gates*` — the cards of the rows the project's listing builds, each `row-gate`'s — never
   `project-gates`, which reads the rows a process holds. Read with every core request answered by
   `answer`, today's entry caches emptied first."
  [s answer]
  (let [projects (distinct (keep #(first (str/split % #"/" 2)) (workstream-keys s)))]
    (empty-entry-caches!)
    (reset-local!)
    (with-redefs [local/answer answer]
      (into {} (for [p projects
                     g (#'work/gates* (keyword p))]
                 [(str p "/" (:ws-id g)) g])))))

(defn of-the-clutch
  "What today's functions answer of the whole clutch, by reading, over store `s`:

   - :live-session — the sessions that are up, as [project name] (`work/live-session-names`), the ports of
     a Session that never opened a Job never probed: a copy's are nobody's;
   - :winding-down — each finished workstream's row of the winding-down band, by its key;
   - :board — the workstreams the board shows, by key;
   - :held-start — each [project session] of a kept start failure `work/held-start?` answers for;
   - :red-schedule — each registered project's red scheduled triggers;
   - :red-unknown — the registered projects of which those are not known, whose other cards stand;
   - :project-gate — each registered project's cards, as a set, as Needs you lists them where every row is
     held: those of the core's asks and stalls (`work/project-gates`), then those of the rows neither makes
     (`work/gates*`), and one of each red trigger;
   - :asked-or-stalled — the cards `work/project-gates` makes of the core's asks and stalls, holding no
     row, by key.

   Read with every core request answered by `answer`."
  [s answer]
  (empty-entry-caches!)
  (reset-local!)
  (with-redefs [local/answer answer
                proc/tcp-open? (constantly false)]
    (let [ks       (keys (:states @(:db s)))
          of       (fn [re] (into (sorted-set) (keep #(second (re-matches re %))) ks))
          projects (into (sorted-set) (map #(first (str/split % #"/" 2))) (workstream-keys s))
          live     (into {} (for [p (of #"session:([^/]+)/.*")] [p (work/live-session-names (keyword p))]))
          rows     (into {} (for [p projects] [p (work/list-workstreams (keyword p))]))
          by-ws    (fn [p xs] (into {} (map (fn [x] [(str p "/" (:ws-id x)) x])) xs))
          asked    (into {} (for [p projects] (by-ws p (#'work/project-gates (keyword p)))))
          redness  (into {} (for [[p] (project/list-projects) :let [p (name p)]]
                              ;; one that throws is as unknown as one not recorded (`work/read-gates`)
                              [p (try (schedules/red (keyword p)) (catch Throwable t {:unknown (or (ex-message t) (str t))}))]))
          red      (update-vals redness :red)]
      {:live-session     (into #{} (for [[p ns] live n ns] [p n]))
       :winding-down     (into {} (for [p projects] (by-ws p (#'work/winding-down* (keyword p) (get live p) (get rows p)))))
       :board            (into #{} (for [[p rs] rows r rs :when (not= :done (:stage r))] (str p "/" (:ws-id r))))
       :held-start       (into #{} (for [{:keys [project session]} (start-failures/kept-index)
                                         :when (and session (#'work/held-start? (keyword project) session))]
                                     [(name project) session]))
       :red-schedule     (into {} (filter (comp seq val)) red)
       :red-unknown      (into #{} (keep (fn [[p r]] (when (:unknown r) p))) redness)
       :project-gate     (into {} (for [p (into projects (keys red))
                                        :let [gs (-> (when (projects p) (merge (by-ws p (#'work/gates* (keyword p)))
                                                                                    (into {} (filter #(str/starts-with? (key %) (str p "/"))) asked)))
                                                     vals set (into (map card/red-schedule-gate) (get red p)))]
                                        :when (seq gs)]
                                    [p gs]))
       :asked-or-stalled asked})))

(defn all
  "Every workstream's readings on store `s`, by key."
  [s]
  (client/use-local!)
  (let [answer (whole-answer s)]
    (into (sorted-map) (map (fn [k] [k (readings s answer k)])) (workstream-keys s))))
