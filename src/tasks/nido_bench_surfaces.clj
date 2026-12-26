(ns tasks.nido-bench-surfaces
  "Bb task entry points for the surface bench: how long the dashboard's pages and the TUI's
   screens take to render, against a clone of the live store and against that clone enlarged
   with synthetic settled workstreams.

   Never reads or writes the live store in place. `surfaces` clones the home (less the
   per-session databases and checkouts, which no surface reads) into the homes of two clutches —
   the live store's and the enlarged one's — that a machine directory of the bench's own
   registers, each with a band reserved from the current clutch's, and runs every measurement in
   a child process whose NIDO_HOME is one of those clones and NIDO_MACHINE that directory, so a
   cache a render writes beside the records lands in the clone and dies with it. The core is not cloned: the
   bench snapshots every workstream the live core holds into the clone, and the child answers
   its core requests from that snapshot in memory — so a render's reads are timed, not the
   socket round trips the daemon would add.

   Examples:
     bb nido:bench:surfaces
     bb nido:bench:surfaces :project \"brian\" :synthetic 4000 :runs 7"
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [nido.coordinator.work :as work]
   [nido.core.client :as client]
   [nido.core.domain :as d]
   [nido.core.local :as local]
   [nido.platform.clutch :as clutch]
   [nido.platform.core :as core]
   [nido.platform.enclosure.container :as container]
   [nido.platform.launch :as launch]
   [nido.platform.process :as process]
   [nido.ui.server :as server]
   [nido.ui.tui :as tui]))

(def ^:private uncloned
  "Top-level store directories no surface reads, left out of the clone: per-session
   state, run checkouts and workspaces — gigabytes that would make the clone the slowest part
   of the bench — and the temporary files live processes hand their Jobs, which go while it copies."
  #{"state" "run-checkouts" "workspaces" "handed"})

(defn- parse-opts [args]
  (let [vs (map #(try (edn/read-string %) (catch Exception _ %)) args)]
    (when (odd? (count vs))
      (throw (ex-info "Options must be key/value pairs" {:args args})))
    (apply hash-map vs)))

(defn- scratch-root
  "Where the bench makes the clones: the temporary directory, and in nido's runtime the cache volume,
   since a container's own /tmp shares no file system with the home."
  []
  (if (container/runtime?) "/nido/cache" "/tmp"))

(defn- clone-argv
  "The argv that copies `from` into directory `into` by cloning where the file system can — macOS's
   clonefile, else a reflink — so little or no data is copied, and nothing written to the clone
   reaches the original."
  [from into]
  (if (str/starts-with? (System/getProperty "os.name") "Mac")
    ["cp" "-cR" from into]
    ["cp" "-R" "--reflink=auto" from into]))

(defn- clone-store!
  "Clone the live store's surface-read directories into `dest` (`clone-argv`)."
  [dest]
  (let [home (core/nido-home)]
    (fs/create-dirs dest)
    (doseq [f (fs/list-dir home)
            :when (not (contains? uncloned (str (fs/file-name f))))]
      (launch/sh! {:timeout-ms 14400000 :check? true :out :inherit :err :inherit}
                  (clone-argv (str f) (str dest "/"))))))

(defn- snapshot-path [home] (fs/path home "bench-core.edn"))

(defn- snapshot-core!
  "Write every workstream the live core holds — its state, and the content of every entry on its
   ledger — into the clone at `home`, for the child to load into a core of its own. The clone of
   the files carries no core: the daemon answers for the live home only."
  [home]
  (let [states (client/value! (client/states "") :states)]
    (spit (str (snapshot-path home))
          (pr-str {:states   states
                   :contents (into {} (for [[k st] states]
                                        [k (client/value! (client/entry-contents k (mapv :seq (:ledger st))) :entries)]))}))))

(defn- add-synthetic!
  "Add workstreams to the snapshot at `home`: `n` of them, the i-th with id `(id-of i)`, the
   identity `(identity-of i)` and the entries `(entries-of i)` — [row content] pairs, numbered
   from 1."
  [home project n id-of identity-of entries-of]
  (let [snap (edn/read-string (slurp (str (snapshot-path home))))
        at   "2026-01-01T00:00:00Z"
        snap (reduce (fn [snap i]
                       (let [k  (client/ws-key project (id-of i))
                             es (map-indexed (fn [n [row content]]
                                               [(assoc row :seq (inc n) :at at :ext "edn") content])
                                             (entries-of i))]
                         (-> snap
                             (assoc-in [:states k] (assoc d/empty-state
                                                          :identity (assoc (identity-of i) :project (keyword project)
                                                                           :created-at at)
                                                          :ledger (mapv first es)))
                             (assoc-in [:contents k] (into {} (map (fn [[r c]] [(:seq r) c])) es)))))
                     snap (range n))]
    (spit (str (snapshot-path home)) (pr-str snap))))


(defn- synthetic-settled!
  "Add `n` settled workstreams to `project` in the store at `home`, each closed :dropped with a
   two-entry ledger — the shape most of the live store's closed history has."
  [home project n]
  (let [id-of #(format "ws-29990101-%06x" %)]
    (add-synthetic! home project n id-of (constantly {:external-refs []})
                    (fn [_] [[{:kind :closed} (pr-str {:format :closed :outcome :dropped :by :bench})]
                             [{:kind :scratch} (pr-str {:format :scratch})]]))))

(defn- load-snapshot!
  "Answer this process's core requests from the snapshot in the store NIDO_HOME names."
  []
  (let [{:keys [states contents]} (edn/read-string (slurp (str (snapshot-path (core/nido-root)))))]
    (client/use-local!)
    (doseq [[k st] states]
      (local/put! k (constantly st) (get contents k)))))

(defn- ms [f]
  (let [t0 (System/nanoTime)]
    (f)
    (/ (- (System/nanoTime) t0) 1e6)))

(defn- median [xs]
  (let [s (vec (sort xs))]
    (nth s (quot (count s) 2))))

(defn- get-page [uri]
  (let [[path q] (str/split uri #"\?" 2)
        resp (#'server/handle-get {:uri path :query-string q :request-method :get :headers {}})]
    (when-not (= 200 (:status resp))
      (throw (ex-info (str "GET " uri " answered " (:status resp)) {:uri uri})))
    resp))

(defn- surfaces-of
  "The surfaces timed, in order: [label thunk]. The TUI's navigation is its return from a
   workstream's detail to the board, which is the board read again."
  [project ws-id]
  [[:inbox        #(get-page "/")]
   [:overview     #(get-page "/workstreams")]
   [:detail       #(get-page (str "/workstreams/" project "/" ws-id))]
   [:tui-board    #(#'tui/board-rows project :all)]
   [:tui-detail   #(#'tui/environment-block project ws-id)]
   [:tui-navigate #(do (#'tui/environment-block project ws-id)
                       (#'tui/board-rows project :all))]])

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  measure
  "In THIS process, against whatever store NIDO_HOME names: hold rows as the dashboard and
   the TUI do (`work/hold!`), time the first render of a cold process — of `first`, the gate
   inbox unless it names another surface — then `runs` renders of each surface, and print the
   medians as EDN. The child half of `surfaces`; run it directly only against a store you can
   lose."
  [& args]
  (let [{:keys [project ws runs first] :or {runs 5 first :inbox}} (parse-opts args)
        project (name project)
        _       (load-snapshot!)
        _       (work/hold!)
        timed   (surfaces-of project ws)
        cold    (ms (some (fn [[k f]] (when (= first k) f)) timed))
        warm    (into {} (for [[k f] timed :when (pos? runs)]
                           [k (median (repeatedly runs #(ms f)))]))]
    (prn {:cold-first-render cold :renders warm})))

(def ^:private bench-band-size
  "How many ports each measuring child's clutch is given, from the band of the clutch the bench
   runs for: two of them fit in the 400 a clutch of the runtime has, less its dashboard's."
  100)

(defn- child-measure!
  "Measure in a fresh child process acting for clutch `c`, as register! answered it, against the
   store in its home: its cold first render is the gate inbox's, or the TUI board's — the TUI's
   cold open — with `first` :tui-board."
  ([c opts] (child-measure! c opts :inbox))
  ([c opts first]
   (let [{:keys [out]} (launch/sh! {:timeout-ms 1800000 :check? true :err :inherit
                                    :env (clutch/child-env c) :dir (core/nido-source-dir)}
                                   "bb" "--config" (str (fs/path (core/nido-source-dir) "bb.edn"))
                                   "nido:bench:surfaces:measure"
                                   ":project" (pr-str (:project opts))
                                   ":ws" (pr-str (:ws opts))
                                   ":runs" (if (= :inbox first) (str (:runs opts)) "0")
                                   ":first" (str first))]
     (edn/read-string (last (str/split-lines out))))))

(defn- measure-store!
  "Both measurements of the store in clutch `c`'s home: the renders, and the TUI's cold open in a process
   of its own, so neither cold start is warmed by the other."
  [c opts]
  (assoc (child-measure! c opts)
         :cold-tui-open (:cold-first-render (child-measure! c opts :tui-board))))

(defn- workstream-count [home project]
  (count (filter #(str/starts-with? % (str project "/"))
                 (keys (:states (edn/read-string (slurp (str (snapshot-path home)))))))))

(defn- print-table [results]
  (let [ks (keys (:renders (second (first results))))]
    (println (format "%-20s %s" "surface (ms)" (str/join "" (map #(format "%14s" (name (first %))) results))))
    (println (format "%-20s %s" "cold first render"
                     (str/join "" (map #(format "%14.0f" (:cold-first-render (second %))) results))))
    (println (format "%-20s %s" "cold TUI open"
                     (str/join "" (map #(format "%14.0f" (:cold-tui-open (second %))) results))))
    (doseq [k ks]
      (println (format "%-20s %s" (name k)
                       (str/join "" (map #(format "%14.0f" (get-in (second %) [:renders k])) results)))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  surfaces
  "Time the dashboard's gate inbox, Workstreams overview and a workstream's detail, and the
   TUI's board, detail screen and navigation, on a clone of the live store and on that clone
   with `:synthetic` settled workstreams added to `:project`. Prints one column per store and
   the store sizes; `:out <path>` also writes the results as EDN.

   Options: :project (default \"nido\"), :ws the detail's workstream (default the newest
   workstream of :project), :synthetic (default 2000), :runs per surface (default 5)."
  [& args]
  (let [opts    (merge {:project "nido" :synthetic 2000 :runs 5} (parse-opts args))
        opts    (update opts :project name)
        ;; The children's machine directory, and the homes of the two clutches it registers:
        ;; each written whole before it is registered, and removed with the machine directory, which holds them.
        machine (str (fs/create-temp-dir {:dir (scratch-root) :prefix "nb-"}))
        home    (clutch/home-of machine "live")
        bhome   (clutch/home-of machine "big")]
    (try
      (println "cloning the store into" home "and" bhome "…")
      (clone-store! home)
      (snapshot-core! home)
      (clone-store! bhome)
      (fs/copy (snapshot-path home) (snapshot-path bhome) {:replace-existing true})
      (synthetic-settled! bhome (:project opts) (:synthetic opts))
      (let [[lo hi] (process/reserve-band! machine (* 2 bench-band-size))
            mid     (+ lo bench-band-size)
            live-c  (clutch/register! {:name "live" :band [lo (dec mid)]} machine)
            big-c   (clutch/register! {:name "big" :band [mid hi]} machine)
            opts    (update opts :ws #(or % (->> (keys (client/value! (client/states (str (:project opts) "/")) :states))
                                                 (keep (comp second client/split-key)) sort last)))
            _       (when (str/blank? (str (:ws opts)))
                      (throw (ex-info (str "bench: project " (:project opts) " holds no workstream to time the detail of — "
                                           "name another :project, or start one")
                                      {:project (:project opts)})))
            n0      (workstream-count home (:project opts))
            live    (measure-store! live-c opts)
            n1      (workstream-count bhome (:project opts))
            big     (measure-store! big-c opts)
            results [[(str "live " n0) live] [(str "enlarged " n1) big]]]
        (println (str "project " (:project opts) ", detail " (:ws opts) ", median of " (:runs opts) " runs"))
        (print-table results)
        (when-let [out (:out opts)]
          (spit (str out) (pr-str {:project (:project opts) :ws (:ws opts) :runs (:runs opts)
                                   :stores (into {} results)})))
        results)
      (finally
        (clutch/remove-machine! machine)
        (fs/delete-tree home)
        (fs/delete-tree bhome)
        (process/release-ports! machine)))))
