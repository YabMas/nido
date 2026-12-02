;; One-off: bring the core store from format 0 to format 1 (see README.md beside this file).
;;
;; Run from the nido checkout, so the store namespace on its classpath is the one that writes
;; format 1:
;;
;;   clojure -M scripts/oneoff/2026-12-core-store-format-1/convert.clj [<db>] [:home <dir>] [:batch <n>]
;;
;; <db> defaults to the current clutch's store (nido.core.release/paths). :home overrides the home
;; the entries are encoded under (default: the directory <db> lies two levels under, as the store
;; reads it) — only for a trial on a copy that should encode as the real store would. :batch is
;; the number of entries per transaction (default 500).

(require '[clojure.string :as str]
         '[next.jdbc :as jdbc]
         '[next.jdbc.result-set :as rs]
         '[nido.core.store])

(def enc            @#'nido.core.store/enc)
(def home-of        @#'nido.core.store/home-of)
(def store-version  @#'nido.core.store/store-version)
(def format-version @#'nido.core.store/format-version)

(def cursor-table "oneoff_format_1_cursor")

(defn- arg-map [args]
  (let [[db & opts] (if (some-> (first args) (str/starts-with? ":")) (cons nil args) args)]
    (assoc (into {} (map (fn [[k v]] [(keyword (subs k 1)) v])) (partition 2 opts)) :db db)))

(defn- core-answers?
  "Whether something listens on the core's socket beside the store: a running core holds the
   store, and this job must never write under it."
  [db]
  (let [sock (java.io.File. (str (home-of db) "/core/core.sock"))]
    (and (.exists sock)
         (try (with-open [_ (java.nio.channels.SocketChannel/open
                             (java.net.UnixDomainSocketAddress/of (.toPath sock)))]
                true)
              (catch Exception _ false)))))

(defn- q1 [c sql & params]
  (jdbc/execute-one! c (into [sql] params) {:builder-fn rs/as-unqualified-lower-maps}))

(defn- secs [t0] (format "%.1fs" (/ (- (System/nanoTime) t0) 1e9)))

(defn convert!
  [{:keys [db home batch]}]
  (let [home  (or home (home-of db))
        batch (parse-long (or batch "500"))
        t0    (System/nanoTime)]
    (when-not (.exists (java.io.File. (str db)))
      (throw (ex-info (str "no store at " db) {})))
    (when (core-answers? db)
      (throw (ex-info (str "the core answers on " (home-of db) "/core/core.sock — stop it first "
                           "(bb nido:core:stop); it is the store's single writer") {})))
    (with-open [c (jdbc/get-connection {:dbtype "sqlite" :dbname (str db)})]
      (jdbc/execute! c ["PRAGMA journal_mode=WAL"])
      (jdbc/execute! c ["PRAGMA synchronous=FULL"])
      ;; Hold the store for the whole run: a core started meanwhile cannot open it.
      (jdbc/execute! c ["PRAGMA locking_mode=EXCLUSIVE"])
      (jdbc/execute! c [(str "CREATE TABLE IF NOT EXISTS " cursor-table
                             "(id INTEGER PRIMARY KEY CHECK (id = 1), ws TEXT NOT NULL, seq INTEGER NOT NULL)")])
      (let [v (store-version c)]
        (if (>= v format-version)
          (do (jdbc/execute! c [(str "DROP TABLE IF EXISTS " cursor-table)])
              (println "store" db "is already at format" v "— nothing to do"))
          (let [total (:n (q1 c "SELECT count(*) AS n FROM entries"))
                start (q1 c (str "SELECT ws, seq FROM " cursor-table " WHERE id = 1"))]
            (println "converting" total "entries of" db "under home" home
                     (if start (str "— resuming after " (pr-str [(:ws start) (:seq start)])) ""))
            (loop [cur start, done (if start
                                     (:n (q1 c "SELECT count(*) AS n FROM entries WHERE (ws, seq) <= (?, ?)"
                                             (:ws start) (:seq start)))
                                     0)]
              (let [rows (jdbc/execute! c (if cur
                                            ["SELECT ws, seq, content FROM entries WHERE (ws, seq) > (?, ?)
                                              ORDER BY ws, seq LIMIT ?" (:ws cur) (:seq cur) batch]
                                            ["SELECT ws, seq, content FROM entries ORDER BY ws, seq LIMIT ?" batch])
                                        {:builder-fn rs/as-unqualified-lower-maps})]
                (if (empty? rows)
                  (jdbc/with-transaction [tx c]
                    (jdbc/execute! tx [(str "DROP TABLE " cursor-table)])
                    (jdbc/execute! tx [(str "PRAGMA user_version = " format-version)]))
                  ;; `enc` is all CPU (EDN read and reprint of each serialized body): encode the
                  ;; batch in parallel, then write it and the cursor in one transaction.
                  (let [encoded (pmap #(assoc % :content (enc home (:content %))) rows)
                        lst     (last rows)]
                    (jdbc/with-transaction [tx c]
                      (doseq [{:keys [ws seq content]} encoded]
                        (jdbc/execute! tx ["UPDATE entries SET content = ? WHERE ws = ? AND seq = ?" content ws seq]))
                      (jdbc/execute! tx [(str "INSERT INTO " cursor-table "(id, ws, seq) VALUES (1, ?, ?)
                                               ON CONFLICT(id) DO UPDATE SET ws = excluded.ws, seq = excluded.seq")
                                         (:ws lst) (:seq lst)]))
                    (let [done (+ done (count rows))]
                      (println (format "  %d/%d entries  %s" done total (secs t0)))
                      (recur (select-keys lst [:ws :seq]) done))))))
            (jdbc/execute! c ["PRAGMA wal_checkpoint(TRUNCATE)"])
            (println "store" db "is at format" (store-version c) "after" (secs t0))))))))

(let [{:keys [db] :as opts} (arg-map *command-line-args*)
      db (or db (:db ((requiring-resolve 'nido.core.release/paths))))]
  (try (convert! (assoc opts :db (str db)))
       (shutdown-agents)
       (catch clojure.lang.ExceptionInfo e
         (binding [*out* *err*] (println "REFUSED:" (ex-message e)))
         (shutdown-agents)
         (System/exit 1))))
