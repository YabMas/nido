(ns nido.bench.memory
  "The admission cost table: what `nido.platform.admission` admits each job kind against, measured
   by running the kind's work as the Job nido starts it — a container of its own in nido's
   runtime — and sampling its container's memory across the run, once per sample. One entry per
   kind, each carrying the measurement it came from; a kind not measured this run keeps the entry
   it had.

   Results land in the checkout's resources/nido/admission/costs.edn."
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.pprint :as pprint]
   [clojure.string :as str]
   [babashka.http-client :as http]
   [nido.design.check :as design]
   [nido.design.explorer :as explorer]
   [nido.platform.admission :as admission]
   [nido.platform.core :as core]
   [nido.platform.enclosure :as enclosure]
   [nido.platform.launch :as launch]
   [nido.session.lifecycle :as lifecycle]
   [nido.session.service-job :as service-job]
   [nido.session.state :as state]))

;; ---------------------------------------------------------------------------
;; The admission cost table
;; ---------------------------------------------------------------------------
;;
;; What `nido.platform.admission` admits each job kind against: the peak memory of the Job's
;; container — a session's start has two — sampled across its run. One entry per kind, each carrying the measurement it came
;; from; a kind with none requests its allocation's cap.

(def ^:private sample-ms 250)

(def ^:private sample-timeout-ms
  "How long one sample may run before it is ended and reads as broken."
  (* 60 60 1000))

(defn- no-peak
  "The refusal of a sample whose Enclosure's memory could not be read, `why` as its driver said it: a
   process of the runtime that reaches no runtime API — the cli, a Job — reads no other container's
   usage, so the bench is run in the core's container there."
  [why]
  (ex-info (str "nido bench: the sample's memory could not be read"
                (when why (str ": " why))
                " — in nido's runtime, run the bench in the core's container"
                " (docker exec nido-<clutch>-core bb --config /opt/nido/src/bb.edn nido:bench:costs …)")
           {:why why}))

(defn- run-job-sampled!
  "Run `argv` in `dir` to its end as the Job `run` — a job port's runner, (fn [argv {:dir
   :timeout-ms :caps :on-start}]) — opens it, in a :job Enclosure of its own with `caps` over its
   class's [jobs-by-type], sampling that Enclosure's memory as it runs: its peak, where the driver
   keeps one, else the most its members held at a sample. Answers `{:peak-bytes :exit :ms}`; an
   exit outside `ok-exits` is a broken sample and throws, as does no runner bound."
  [run argv dir & {:keys [ok-exits caps] :or {ok-exits #{0}}}]
  (let [run   (or run
                  (throw (ex-info "nido bench: no job port is bound, so the sample cannot run as its Job" {:argv argv})))
        t0    (System/currentTimeMillis)
        enc   (promise)
        r     (future (run (mapv str argv) (cond-> {:dir (str dir) :timeout-ms sample-timeout-ms
                                                    :on-start #(deliver enc (:enclosure %))}
                                             caps (assoc :caps caps))))
        reading (fn [id] (let [u (:usage (try (enclosure/sample launch/call! id) (catch Throwable _ nil)))]
                           (max (or (get-in u [:mem-peak :value]) 0) (or (get-in u [:mem-bytes :value]) 0))))
        peak  (loop [peak 0]
                (let [id   (deref enc 100 nil)
                      peak (if id (max peak (reading id)) peak)]
                  (if (realized? r)
                    peak
                    (do (Thread/sleep (long sample-ms)) (recur peak)))))
        {:keys [exit err timed-out not-started message]} @r
        exit  (cond timed-out :timed-out not-started :not-started :else exit)]
    (when-not (ok-exits exit)
      (throw (ex-info (str (str/join " " (take 4 argv)) "… exited " exit ": " (str/trim (str (or message err))))
                      {:argv argv :exit exit})))
    (when-not (pos? peak)
      (throw (no-peak (some-> (deref enc 0 nil) (#(enclosure/sample launch/call! %)) :why))))
    {:peak-bytes peak :exit exit :ms (- (System/currentTimeMillis) t0)}))

(def ^:private drawing
  "The view an explorer sample draws: a whole vocabulary, each shape with its attributes — the
   widest a person opens."
  "plane=domain&nest=declares-shape,attribute&link=refers-to,embeds,draws-on")

(defn- explorer-sampled!
  "Start fukan's explorer over the vocabulary of the checkout `dir`, as the dashboard does, have it
   draw `drawings` times once it serves, and end it: its Enclosure's memory peak from its start to
   its last drawing. One that never serves, or whose Enclosure's memory cannot be read, is a broken
   sample and throws."
  [dir drawings]
  (let [t0       (System/currentTimeMillis)
        h        (explorer/start! "nido" (str dir) {:plane "domain"})
        deadline (+ t0 sample-timeout-ms)]
    (try
      (loop []
        (let [{:keys [status host port error]} (explorer/address h)]
          (cond
            (= :serving status)
            (dotimes [_ drawings]
              (let [r (http/get (str "http://" host ":" port "/api/drawing?" drawing) {:throw false})]
                (when-not (= 200 (:status r))
                  (throw (ex-info (str "nido bench: the explorer answered " (:status r)) {:status (:status r)})))))
            (or (not= :starting status) (< deadline (System/currentTimeMillis)))
            (throw (ex-info (str "nido bench: the explorer did not serve: " (or error (name status))) {:status status}))
            :else (do (Thread/sleep (long sample-ms)) (recur)))))
      (let [u    (enclosure/sample launch/call! (deref (get-in h [:job :enclosure]) 0 nil))
            peak (or (get-in u [:usage :mem-peak :value]) 0)]
        (when-not (pos? peak) (throw (no-peak (:why u))))
        {:peak-bytes peak :exit 0 :ms (- (System/currentTimeMillis) t0)})
      (finally (explorer/stop! h)))))

(def ^:private ^:dynamic *peak-wait-ms*
  "How long a session-start sample waits, after its bring-up, for the session container's next
   heartbeat to write its memory peak (it writes one every fifteen seconds)."
  60000)

(defn- written-peak
  "The memory peak session `session` of `project`'s container wrote beside its heartbeat at or
   after `since` (epoch ms), waiting up to `*peak-wait-ms*` for it; nil where none was written."
  [project session since]
  (let [f (fs/file (state/instance-state-dir (state/session-key project session)) "memory-peak")
        deadline (+ (System/currentTimeMillis) *peak-wait-ms*)]
    (loop []
      (let [v (when (and (fs/exists? f) (>= (.lastModified f) since))
                (some-> (try (slurp f) (catch Exception _ nil)) str/trim parse-long))]
        (cond v v
              (> (System/currentTimeMillis) deadline) nil
              :else (do (Thread/sleep 1000) (recur)))))))

(defn- session-start-sampled!
  "Bring a fresh session of `project` up — a worktree of its own, its container from the project's
   session image and its copy of each of the project's services, as any session start — and add up
   the memory peaks, each from its own cgroup (memory.peak), of the two containers it ran in: the
   session's, which writes its own beside its heartbeat, at the end of the bring-up, and the verb
   container that made it, which its answer carries (:verb-memory-peak) — the bring-up's script and
   all it started. The two at their most need not fall together, so the sum is never too small.
   Then destroy it. Answers `{:peak-bytes :exit :ms}`; a bring-up that fails, or either peak
   unknown, throws."
  [project]
  (let [n  (str "cost-bench-" (System/currentTimeMillis))
        o  {:project project}
        t0 (System/currentTimeMillis)]
    (try
      (let [verb (:verb-memory-peak (lifecycle/up! n o))
            _    (when-not (and (int? verb) (pos? verb))
                   (throw (ex-info (str "session " project "/" n " came up, but the memory peak of the verb container"
                                        " that brought it up is not known")
                                   {:session n})))
            t1   (System/currentTimeMillis)
            peak (written-peak project n t1)]
        (when-not (and (int? peak) (pos? peak))
          (throw (ex-info (str "session " project "/" n " came up, but its container wrote no memory peak")
                          {:session n})))
        {:peak-bytes (+ peak verb) :exit 0 :ms (- t1 t0)})
      (finally
        (try (lifecycle/destroy! n (assoc o :delete-branch? true))
             (catch Throwable t (println (str "  could not destroy " project "/" n ": " (ex-message t)))))))))

(def ^:private agent-prompt
  (str "Read bb.edn and README.md in this directory with your tools, then reply with one line: "
       "how many tasks bb.edn defines. Do not edit anything."))

(defn- cost-benches
  "Each admitted kind's bench: a description, and a thunk that runs one sample and answers its
   peak. Every sample starts its job under a lease of the job's kind, as nido starts it, admitted
   like any start — a kind with no cost yet requests its allocation's cap. `nido-dir` is the checkout measured over — nido's own canvas is the largest model a
   fukan reading here takes, and its tree what an agent run works in. :session-start is measured
   only for the project `opts` names (:project): a session start is of a project's session image."
  [nido-dir opts]
  (cond->
  {:fukan
   {:bench (str "fukan check over nido's canvas (" nido-dir ")")
    :run   (fn []
             (let [{:keys [cmd src spec-dirs]} (design/design-of "nido" nido-dir)]
               ;; A fukan reading like any nido starts — a :fukan-check Job in its capped
               ;; Enclosure; check exits 1 when the code does not stand the declaration up — a
               ;; reading all the same.
               (run-job-sampled! design/*runner*
                                 (vec (concat cmd ["check" "--src" src "--spec-dirs" (str/join "," spec-dirs)]))
                                 nido-dir :ok-exits #{0 1} :caps design/fukan-caps)))}

   :explorer
   {:bench (str "fukan's explorer over nido's vocabulary (" nido-dir "), its model built and drawn six times")
    :run   #(explorer-sampled! nido-dir 6)}

   :agent-run
   {:bench (str "claude -p over nido's checkout, reading two files with its tools")
    :run   (fn []
             ;; An agent run like any nido starts: a Job of its own in its :job Enclosure.
             (run-job-sampled! (service-job/command-runner :agent-run)
                               ["claude" "-p" agent-prompt "--output-format" "json"
                                "--setting-sources" "user,project" "--dangerously-skip-permissions"]
                               nido-dir))}}
    (:project opts)
    (assoc :session-start
           {:bench (str "nido session:up of a fresh " (name (:project opts)) " session in nido's runtime"
                        " (its worktree, its container from the project's session image, its copy of each"
                        " service), the memory peaks of its container and of the verb container that brought it up, added")
            :run   #(session-start-sampled! (name (:project opts)))})))

(defn- cost-table-file [nido-dir]
  (fs/file nido-dir "resources" "nido" "admission" "costs.edn"))

(defn- host-name []
  (or (some-> (try (slurp "/etc/hostname") (catch Exception _ nil)) str/trim not-empty)
      (System/getenv "HOSTNAME")
      (.getHostName (java.net.InetAddress/getLocalHost))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  measure-costs!
  "Measure each admitted job kind's peak — the peak memory of its Job's container, or for a
   session's start of the two it runs in (`session-start-sampled!`), sampled across
   `:samples` runs (default 3) — and write the admission cost table, one entry per
   kind with the measurement it came from. `:kinds` picks (default: every kind, :session-start
   only with `:project`, the project whose sessions it starts); a kind not
   measured this run keeps the entry it had. Writes into the checkout at `:nido-dir` (default:
   the one this runs from). `:host` names the machine measured on where this process's own host
   name does not (in nido's runtime it is its container's). Answers the table written."
  [{:keys [kinds samples nido-dir project host]
    :or   {samples 3}}]
  (let [nido-dir (str (or nido-dir (core/nido-source-dir)))
        benches  (cost-benches nido-dir {:project project})
        kinds    (or (seq (map keyword kinds)) (keys benches))
        file     (cost-table-file nido-dir)
        old      (when (fs/exists? file) (edn/read-string (slurp file)))
        measured (into {}
                       (for [k kinds
                             :let [{:keys [bench run]} (or (benches k)
                                                           (throw (ex-info (str "no bench for kind " k
                                                                                (when (= :session-start k)
                                                                                  " without a project to start a session of (:project <p>)"))
                                                                           {:kind k})))
                                   _     (println (str "measuring " (name k) " — " bench))
                                   runs  (vec (for [i (range samples)]
                                                (let [r (run)]
                                                  (println (format "  sample %d: peak %.2f GiB in %.1fs" (inc i)
                                                                   (/ (double (:peak-bytes r)) 1073741824)
                                                                   (/ (:ms r) 1000.0)))
                                                  r)))]]
                         [k {:kind       k
                             :peak-bytes (apply max (map :peak-bytes runs))
                             :measured   {:at      (str (java.time.Instant/now))
                                          :host    (or (some-> host str not-empty) (host-name))
                                          :samples samples
                                          :bench   (str "bb nido:bench:costs — " bench
                                                        "; peaks " (str/join ", " (map :peak-bytes runs)))}}]))
        ;; Nothing is replaced unless every new entry is one the gate reads as measured: a table it
        ;; refuses would refuse every start of every kind.
        _        (when-let [bad (seq (remove admission/valid-cost? (vals measured)))]
                   (throw (ex-info (str "nido bench: not a measurement, nothing written: "
                                        (str/join ", " (map #(str (name (:kind %)) " " (:peak-bytes %)) bad)))
                                   {:entries (vec bad)})))
        table    (merge (into {} (map (juxt :kind identity)) (:costs old)) measured)
        out      {:costs (vec (sort-by :kind (vals table)))}]
    (fs/create-dirs (fs/parent file))
    (spit file (str ";; The admission cost table: each job kind's measured peak, written by\n"
                    ";; `bb nido:bench:costs`. Never edit a figure by hand — re-measure it.\n"
                    (with-out-str (pprint/pprint out))))
    (println (str "wrote " file))
    out))
