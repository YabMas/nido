(ns tasks.nido-bench
  "Bb task entry points for bench runs.

   Examples:
     bb nido:bench:costs [:kinds [:fukan :agent-run]] [:samples 3]
     bb nido:census [:port 8800] [:loads 3] [:project nido] [:deadline-s 90] [:out census.edn]"
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [nido.bench.memory :as bench]
   [nido.boot.jobs :as jobs]
   [nido.core.client :as client]
   [nido.platform.enclosure.container :as container]
   [nido.platform.launch :as launch]
   [nido.platform.runtime :as runtime]
   [nido.ui.server :as server]))

(defn- parse-opts [args]
  (if (empty? args)
    {}
    (let [parse-arg (fn [arg]
                      (try (edn/read-string arg) (catch Exception _ arg)))
          values (map parse-arg args)]
      (when (odd? (count values))
        (throw (ex-info "Options must be key/value pairs" {:args args})))
      (apply hash-map values))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  costs
  "Measure the admission cost table. See nido.bench.memory/measure-costs!."
  [& args]
  (bench/measure-costs! (parse-opts args)))

;; ---------------------------------------------------------------------------
;; The census: every page the dashboard lists, as a browser loads it

(def ^:private census-wall-ms
  "The whole census's wall clock, from its start to the browser closed: starting the browser,
   finding each parameterised page's instance, every load and closing it each wait only for what is
   left of it. A load is not started once the loads'
   share is spent; what was not taken is reported as not measured, never dropped. Under the ten
   minutes a census must end within."
  (* 9 60 1000))

(def ^:private close-reserve-ms
  "What of `census-wall-ms` the loads leave for closing the browser."
  30000)

(defn- now-ms [] (System/currentTimeMillis))

(defn- within
  "`(f)`, or ::timed-out when it has not answered within `ms`. It runs on a daemon thread, so a call
   that never answers — a core that accepted the connection and stopped replying — neither holds the
   census past its wall clock nor keeps the process alive after it."
  [ms f]
  (let [r (promise)
        t (doto (Thread. ^Runnable (fn [] (deliver r (try {:ok (f)} (catch Throwable e {:thrown e})))))
            (.setDaemon true)
            (.start))]
    (let [v (deref r ms ::timed-out)]
      (if (= ::timed-out v)
        (do (.interrupt t) ::timed-out)
        (if-let [e (:thrown v)] (throw e) (:ok v))))))

(def ^:private nav-timing-js
  "The browser's navigation timing of the document it is showing, as JSON."
  (str "JSON.stringify((e => e && {name: e.name, type: e.type, status: e.responseStatus,"
       " responseStart: e.responseStart,"
       " domContentLoaded: e.domContentLoadedEventEnd, load: e.loadEventEnd})"
       "(performance.getEntriesByType('navigation')[0]))"))

(defn- browser-installed?
  "Whether agent-browser is on PATH: the census's image installs it, nido's release image does not."
  []
  (some? (fs/which "agent-browser")))

(defn- browser
  "Run agent-browser on `session` — `{:name :timeout-ms}` — with `args`, waiting at most `ms`: its
   trimmed stdout, or ::timed-out (the process is killed) or {::failed <stderr>}."
  [{session :name :keys [timeout-ms]} ms & args]
  (let [cmd    (concat ["agent-browser" "--session" session]
                       ;; Chrome refuses to start without a usable sandbox in a container (and where
                       ;; unprivileged user namespaces are off); the census loads loopback only.
                       ["--args" "--no-sandbox"]
                       args)
        ;; agent-browser's own action timeout (25s by default) would cut a navigation before
        ;; the census's deadline does. One value for the session's every command: a command
        ;; with a different environment relaunches the browser, which restores the page it was
        ;; showing — a reload, not the load the census asked for.
        r      (launch/call! (vec cmd) {:timeout-ms (long ms)
                                        :env {"AGENT_BROWSER_DEFAULT_TIMEOUT" (str timeout-ms)}})]
    (cond
      (:timed-out r)    ::timed-out
      (:not-started r)  {::failed (str (:message r))}
      (zero? (:exit r)) (str/trim (:out r))
      :else             {::failed (str/trim (str (:err r) (:out r)))})))

(defn- load-once
  "One load of `url` in `session`, within `ms`: `{:ms <loadEventEnd>}` read from the browser's
   navigation timing of that load, or `{:error …}` — among them a timing that is not of a
   navigation to `url` (a reload, or another document), and a load not answered 200."
  [session url ms]
  (let [t0 (System/currentTimeMillis)
        o  (browser session ms "open" url)]
    (cond
      (= ::timed-out o) {:error :timed-out}
      (map? o)          {:error (::failed o)}
      :else
      (let [left (- ms (- (System/currentTimeMillis) t0))
            raw  (if (pos? left) (browser session left "eval" nav-timing-js) ::timed-out)
            e    (when (string? raw)
                   (try (some-> (json/parse-string (json/parse-string raw)) not-empty)
                        (catch Exception _ nil)))]
        (cond
          (= ::timed-out raw)                          {:error :timed-out}
          (not (map? e))                               {:error (str "no navigation timing: " raw)}
          (not (and (= url (get e "name")) (= "navigate" (get e "type"))))
          {:error (str "timing not of this load: " (get e "type") " " (get e "name"))}
          (not= 200 (get e "status"))                  {:error (str "HTTP " (get e "status"))}
          (not (pos? (double (or (get e "load") 0)))) {:error :load-not-finished}
          :else {:ms (Math/round (double (get e "load")))
                 :response-ms (Math/round (double (get e "responseStart" 0)))})))))

(defn ^{:malli/schema [:=> [:cat [:sequential number?]] [:maybe number?]]}
  median
  "The median of `xs`, or nil when there are none."
  [xs]
  (when (seq xs)
    (let [v (vec (sort xs)) n (count v) h (quot n 2)]
      (if (odd? n) (v h) (/ (+ (v (dec h)) (v h)) 2.0)))))

(def ^:private least-samples
  "The fewest loads a page's figure is the median of."
  3)

(defn ^{:malli/schema [:=> [:cat :map :any] [:vector :map]]}
  census*
  "Load every page of `(server/page-routes)` `:loads` times through `load!` — `(load! url ms)` →
   `{:ms n}` or `{:error e}` — and answer one row per page: `:path`, `:url` (nil when a
   parameterised page has no instance), `:samples` (ms), `:median` (nil under `least-samples`
   samples, too few to be the page's figure), `:errors`, and `:status`
   :ok, :timed-out (a load, or finding a parameterised page's instance, missed its deadline),
   :failed (a load, or seeking a parameterised page's instance, went wrong), :no-instance or :not-measured (the census's budget was spent before it, or before its
   instance was sought). Every wait is bounded by what is left of `:budget-ms`. A page is never
   dropped. Pages are loaded round-robin, so whatever the budget cuts is spread across pages rather
   than taken from the last ones."
  [{:keys [base loads project deadline-ms budget-ms] :as _opts} load!]
  (let [t0    (now-ms)
        left  #(- budget-ms (- (now-ms) t0))
        pages (mapv (fn [{:keys [path instance] :as pg}]
                      (let [spent (and instance (<= (left) 0))
                            inst  (cond (not instance) path
                                        spent          nil
                                        :else          (try (within (left) #(instance {:project project}))
                                                            (catch Exception e
                                                              {::lost (str "its instance could not be sought: "
                                                                           (or (ex-message (or (ex-cause e) e)) (ex-message e) (class e)))})))
                            lost  (if (= ::timed-out inst) :timed-out (::lost inst))]
                        (cond-> (assoc pg :url (when-not lost (some->> inst (str base))) :samples []
                                       :errors (if lost [lost] []))
                          spent (assoc :unsought true))))
                    (:pages (server/page-routes)))
        spent? #(< (left) 1000)
        rows  (loop [rows pages round 0]
                ;; no round starts once the budget is spent, however many were asked for
                (if (or (>= round loads) (spent?) (not-any? :url rows))
                  rows
                  (recur (mapv (fn [{:keys [url] :as r}]
                                 (if (or (nil? url) (spent?))
                                   r
                                   (let [o (load! url (min deadline-ms (left)))]
                                     (if (:ms o)
                                       (update r :samples conj (:ms o))
                                       (update r :errors conj (:error o))))))
                               rows)
                         (inc round))))]
    (mapv (fn [{:keys [url samples errors unsought] :as r}]
            (-> (select-keys r [:path :title :url :samples :errors :found-by])
                (assoc :median (when (<= least-samples (count samples)) (median samples))
                       :status (cond
                                 (some #{:timed-out} errors) :timed-out
                                 unsought :not-measured
                                 (seq errors) :failed
                                 (nil? url) :no-instance
                                 (< (count samples) loads) :not-measured
                                 :else :ok))))
          rows)))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:maybe :string]]}
  census-failure
  "Why a census with rows `rows` (`census*`) failed: the pages that failed or timed out, or that none
   of those asked for loaded; nil where one did and none failed. A page the budget left unmeasured is no failure of its
   own, nor is one its project has no instance of. Pure."
  [rows]
  (let [bad (filter (comp #{:failed :timed-out} :status) rows)]
    (cond (seq bad) (str (count bad) " of " (count rows) " pages did not load: " (str/join ", " (map :path bad)))
          (and (seq rows) (not-any? (comp #{:ok} :status) rows)) (str "none of " (count rows) " pages loaded"))))

(defn- print-census [rows {:keys [base loads elapsed-ms]}]
  (println (format "census · %s · %d load(s) per page · %.1fs" base loads (/ elapsed-ms 1000.0)))
  (println (format "  %-34s %9s  %-10s %s" "page" "median" "status" "samples (ms)"))
  (doseq [{:keys [path url median status samples errors]}
          (sort-by (comp - #(or % -1) :median) rows)]
    (println (format "  %-34s %9s  %-10s %s%s"
                     (if (and url (not= path (str/replace url #"^https?://[^/]+" ""))) (str/replace url #"^https?://[^/]+" "") path)
                     (if median (format "%.0fms" (double median)) "—")
                     (name status)
                     (str/join " " samples)
                     (if (seq errors) (str "  errors: " (str/join "; " (map str errors))) ""))))
  (println "  left out, as the dashboard's page list names them:")
  (doseq [{:keys [route why]} (:left-out (server/page-routes))]
    (println (str "    " route " — " why))))

(def ^:private census-end-ms
  "What a census run as a Job is given past `census-wall-ms` to print what it has and be answered."
  30000)

(def ^:private least-left-ms
  "The least a census waiting for its image leaves for loading pages: with less it ends."
  60000)

(defn- census-until
  "When (epoch ms) this census must have ended, as the census that runs it as its Job says
   (`NIDO_CENSUS_UNTIL`), or nil: what waiting for the image and the Job's turn took is off its time."
  []
  (some-> (System/getenv "NIDO_CENSUS_UNTIL") parse-long))

(def ^:private census-poll-ms "How often the census asks again while its image builds." 5000)

(defn- census-image
  "The census's image, asked of the core (`nido.platform.runtime/census-image!`) until it is built or
   less than `least-left-ms` is left before `until`: its tag, or throws saying why not. The core goes
   on building an image nobody waits for."
  [until]
  (loop [said? false]
    (let [a (client/runtime! :census-image {})]
      (cond
        (:image a) (:image a)
        (:building a) (do (when-not said?
                            (println "census · building its image" (:building a) "FROM the release (a browser: minutes, once)")
                            (flush))
                          (when (< (- until (now-ms)) least-left-ms)
                            (throw (ex-info (str "census refused: its image " (:building a) " is still being built,"
                                                 " which the core goes on with — run it again in some minutes")
                                            {:babashka/exit 1})))
                          (Thread/sleep (long census-poll-ms))
                          (recur true))
        :else (throw (ex-info (str "census refused: " (or (:refused a) (:why a) (:message a) (pr-str a)))
                              {:babashka/exit 1}))))))

(defn ^{:malli/schema [:=> [:cat [:sequential :string] [:maybe :string]] [:vector :string]]}
  census-job-argv
  "What the census runs as its Job in the census's image, given the census's own `args`: the same
   verb, against the clutch `clutch`'s dashboard by its name on the clutch's network where `args`
   names no :host — a Job's loopback holds no dashboard — on the port it serves inside it unless
   `args` names one. Pure."
  [args clutch]
  (let [given (set (take-nth 2 args))]
    (vec (concat ["bb" "--config" (str runtime/release-src "/bb.edn") "nido:census"]
                 args
                 (when-not (given ":host") [":host" (str "nido-" clutch "-dashboard")])
                 (when-not (given ":port") [":port" (str runtime/ui-port)])))))

(defn ^{:malli/schema [:=> [:cat [:sequential :string] :string] [:vector :string]]}
  shared-out
  "The census's `args` with :out as a path its Job can write and its caller can read: made absolute
   from `cwd`, and refused (thrown) unless it lies on the machine or the code volume, which every
   container of the runtime mounts — any other path is the Job's own and goes with its container. Pure."
  [args cwd]
  (vec (mapcat (fn [[k v]]
                 (if (and (= ":out" k) v)
                   (let [path (str (fs/normalize (fs/path cwd v)))]
                     (when-not (some #(str/starts-with? path %) ["/nido/machine/" "/nido/code/"])
                       (throw (ex-info (str "census refused: :out " path " lies on no volume the census's Job shares,"
                                            " so the file would go with its container — name a path under"
                                            " /nido/code or /nido/machine")
                                       {:babashka/exit 1})))
                     [k path])
                   (if (nil? v) [k] [k v])))
               (partition-all 2 args))))

(defn- census-as-job!
  "Run the census as a Job in the census's image (`census-image`), its output echoed as it runs;
   its exit. One wall clock holds it all, the image's build and the Job's turn included."
  [args]
  (let [args  (shared-out (mapv str args) (System/getProperty "user.dir"))
        until (+ (now-ms) census-wall-ms)
        left  #(max 1 (+ (- until (now-ms)) census-end-ms))
        r     (within (left)
                      (bound-fn []
                        (let [image (census-image until)]
                          ((jobs/command-runner :census) (census-job-argv args (System/getenv "NIDO_CLUTCH"))
                           {:dir runtime/release-src
                            :env {"NIDO_CENSUS_JOB" "1" "NIDO_CENSUS_UNTIL" (str until)} :echo? true
                            :caps {:image image} :timeout-ms (left)}))))
        r     (if (= ::timed-out r) {:timed-out true} r)]
    (when-let [e (not-empty (:err r))] (binding [*out* *err*] (print e) (flush)))
    (cond (:exit r)      (:exit r)
          (:timed-out r) (do (println "census · its Job had not ended, or not had its turn, within the census's time — run it again") 1)
          :else          (do (println "census · its Job did not run:" (:message r)) 1))))

(declare run-census!)

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  census
  "bb nido:census [:host h] [:port n] [:loads n] [:project p] [:deadline-s n] [:out path] — every page the
   dashboard at that host (default localhost) and port lists (`nido.ui.server/page-routes`, its parameterised ones by
   the instance it names for :project, default nido), each loaded :loads times (default and least
   3) in a browser driven through agent-browser, printed as one overview: each page's median of
   the loads' navigation timing (loadEventEnd), and its samples. Every load has a deadline
   (:deadline-s, default 90) and the whole census, browser start and close included, a nine-minute
   wall clock — in the runtime the build of its image and its Job's turn included, and one whose
   image is not built by then ends saying to run it again; a page whose load missed one is
   reported with the samples it has. :out also writes the rows as EDN; in the runtime it must
   lie on a volume the census's Job shares (`shared-out`). The census loads every page
   the list holds and leaves out only what the list names as left out. It exits 1, once it has
   printed and written what it has, where a page did not load or none did (`census-failure`).

   nido's release image carries no browser. In nido's runtime, where none is on PATH, the census
   runs itself as a Job in the census's image — the release with a browser, which the core builds
   on demand (`nido.platform.runtime/census-image!`) — against the clutch's dashboard by name."
  [& args]
  (cond
    (browser-installed?) (apply run-census! args)
    (and (container/runtime?) (str/blank? (System/getenv "NIDO_CENSUS_JOB")))
    (let [e (census-as-job! args)]
      (when-not (zero? e) (throw (ex-info "census failed" {:babashka/exit e}))))
    :else
    (do (binding [*out* *err*]
          (println "census REFUSED · agent-browser is not on PATH here, and the census can run as a"
                   "Job of its own image only in nido's runtime"))
        (throw (ex-info "census refused: no browser" {:babashka/exit 1})))))

(defn- run-census!
  "The census itself, here, with agent-browser on PATH (`census`)."
  [& args]
  (let [opts    (parse-opts args)
        port    (or (:port opts) 8800)
        loads   (max least-samples (or (:loads opts) least-samples))
        project (name (or (:project opts) "nido"))
        base    (str "http://" (or (some-> (:host opts) str) "localhost") ":" port)
        deadline (* 1000 (or (:deadline-s opts) 90))
        session {:name (str "nido-census-" port) :timeout-ms deadline}
        t0      (now-ms)
        until   (min (+ t0 census-wall-ms) (or (census-until) Long/MAX_VALUE))
        left    #(- until (now-ms))
        _       (browser session (max 1 (min 60000 (- (left) close-reserve-ms))) "open" "about:blank")
        rows    (try
                  (census* {:base base :loads loads :project project
                            :deadline-ms deadline
                            :budget-ms (- (left) close-reserve-ms)}
                           (partial load-once session))
                  (finally (browser session (max 1 (left)) "close")))
        elapsed (- (now-ms) t0)]
    (print-census rows {:base base :loads loads :elapsed-ms elapsed})
    (when-let [out (:out opts)]
      (spit (str out) (pr-str {:base base :loads loads :elapsed-ms elapsed
                               :at (str (java.time.Instant/now)) :pages rows}))
      (println "  written to" (str out)))
    (when-let [why (census-failure rows)]
      (println "census FAILED ·" why)
      (flush)
      (throw (ex-info (str "census failed: " why) {:babashka/exit 1})))
    rows))
