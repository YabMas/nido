(ns tasks.nido-machine-cmd
  "`bb nido:machine:show [:window 1h|24h|7d]` — the machine model as text, for an agent or a person
   without the dashboard: every section the Machine page shows, from the same model
   (`nido.coordinator.view.machine`), computed once for this call.

   A partial figure is written with ≈ and an unavailable one as —, each with a numbered note under
   its section saying why. Every live session's service scopes are named by their unit, so a
   figure can be read again with `systemctl --user status <unit>`.

   Ends in -cmd because its path, nido:machine, would otherwise pair with
   nido.coordinator.view.machine."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.coordinator.view.machine :as machine]
   [nido.platform.admission :as admission]
   [nido.platform.core :as core]
   [nido.platform.process :as proc]
   [nido.platform.task-args :as task-args]
   [nido.session.fleet :as fleet]))

;; ── writing figures ──────────────────────────────────────────────────────────

(def ^:private ^:dynamic *notes*
  "The reasons the current section's partial and unavailable figures carry, in order."
  nil)

(defn- note! [why]
  (let [i (.indexOf ^java.util.List (vec @*notes*) why)]
    (if (neg? i)
      (do (swap! *notes* conj why) (count @*notes*))
      (inc i))))

(defn- fig
  "A Figure as text, its number written by `fmt`."
  [f fmt]
  (cond (number? f) (fmt f)
        (contains? f :value) (str (fmt (:value f)) "≈" (note! (:partial f)))
        :else (str "—" (note! (:unavailable f)))))

(defn- fmt-bytes [v] (proc/human-bytes (long v)))
(defn- fmt-rate [v] (str (proc/human-bytes (long v)) "/s"))
(defn- fmt-pct [v] (format "%.1f%%" (* 100.0 v)))
(defn- fmt-ratio [v] (format "%.2f" (double v)))
(defn- fmt-secs [v]
  (let [v (double v)]
    (cond (< v 120) (format "%.1f s" v)
          (< v 7200) (format "%.1f min" (/ v 60))
          :else (format "%.1f h" (/ v 3600)))))

(defn- clock [ms]
  (when ms
    (.format (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm")
             (java.time.LocalDateTime/ofInstant (java.time.Instant/ofEpochMilli ms) (java.time.ZoneId/systemDefault)))))

(defn- owner-label
  [{:keys [lane project ws-id turn trigger-run loop runtime-key service home cluster verb worktree]}]
  (case lane
    :workstream-turn (str "turn " turn " · " project "/" ws-id)
    :trigger-run     (str "trigger run " project "/" trigger-run)
    :review-loop     (str "review loop " loop)
    :runtime-service (str service " · " project (when runtime-key (str "--" runtime-key)))
    :database        (str "postgres " home "/" cluster)
    :fukan-check     (str "fukan " verb " · " worktree)
    :nido-service    (str "nido " service)
    :unattributed    "unattributed"
    (str lane)))

(defn- table
  "Rows of cells as aligned columns under `header`."
  [header rows]
  (let [all (cons header rows)
        widths (apply map (fn [& cells] (apply max (map (comp count str) cells))) all)
        line (fn [cells] (str "  " (str/trimr (str/join "  " (map (fn [w c] (format (str "%-" w "s") (str c))) widths cells)))))]
    (println (line header))
    (doseq [r rows] (println (line r)))))

(defmacro ^:private section
  "Print a section's heading and body, then the notes its figures carry."
  [title & body]
  `(binding [*notes* (atom [])]
     (println)
     (println (str "── " ~title))
     ~@body
     (doseq [[i# why#] (map-indexed vector @*notes*)]
       (println (str "   [" (inc i#) "] " why#)))))

(defn- rows-of
  "A section's rows through `f`, or why they could not be read."
  [sec f]
  (if-let [why (:unreadable sec)]
    (println (str "  could not be read: " why))
    (f (:rows sec))))

;; ── the sections ─────────────────────────────────────────────────────────────

(def ^:private now-figures
  [[:cpu-busy "CPU busy" fmt-pct] [:load1-per-core "load/core 1m" fmt-ratio]
   [:load5-per-core "5m" fmt-ratio] [:load15-per-core "15m" fmt-ratio]
   [:psi-cpu-some "PSI cpu some" fmt-pct] [:psi-memory-some "memory some" fmt-pct]
   [:psi-memory-full "memory full" fmt-pct] [:psi-io-some "io some" fmt-pct]
   [:psi-io-full "io full" fmt-pct] [:mem-available "memory available" fmt-bytes]
   [:mem-total "of" fmt-bytes] [:swap-used "swap used" fmt-bytes]
   [:disk-read "disk read" fmt-rate] [:disk-write "write" fmt-rate]])

(def ^:private trend-format
  {:cpu-busy fmt-pct :psi-cpu-some fmt-pct :psi-memory-some fmt-pct :psi-memory-full fmt-pct
   :psi-io-some fmt-pct :psi-io-full fmt-pct :mem-available fmt-bytes :mem-total fmt-bytes
   :swap-used fmt-bytes :disk-read fmt-rate :disk-write fmt-rate :disk-free fmt-bytes})

(defn- print-host [{:keys [host]}]
  (section "The host now"
    (println (str "  cores " (fig (:cores host) str)))
    (println (str "  " (str/join " · " (for [[k label fmt] now-figures] (str label " " (fig (get-in host [:now k]) fmt))))))
    (doseq [{:keys [unit free size]} (:mounts host)]
      (println (str "  mount " unit ": " (fig free fmt-bytes) " free of " (fig size fmt-bytes))))))

(defn- spike-events [events]
  (if (empty? events)
    "no session or run started or stopped in its span"
    (str/join ", " (for [{:keys [event owner]} events] (str (name event) " " (owner-label owner))))))

(def ^:private spikes-shown
  "How many of a trend's spikes the text prints — the farthest from its p50. A near-flat series
   flags every change as a spike, and a page of those buries the ones that matter."
  5)

(defn- print-trends [{:keys [host]}]
  (section "Over the window"
    (table ["trend" "p50" "p95" "max" "spikes"]
           (for [{:keys [metric unit p50 p95 max spikes]} (:trends host)
                 :let [fmt (trend-format metric fmt-ratio)]]
             [(str (name metric) (when unit (str " " unit))) (fig p50 fmt) (fig p95 fmt) (fig max fmt) (count spikes)]))
    (doseq [{:keys [metric unit spikes p50]} (:trends host)
            :let [mid (if (number? p50) p50 (:value p50 0))
                  shown (->> spikes (sort-by #(- (Math/abs (- (double (:v %)) mid)))) (take spikes-shown) (sort-by :t))]]
      (doseq [{:keys [t v events]} shown]
        (println (str "  spike " (name metric) (when unit (str " " unit)) " at " (clock t) ": "
                      ((trend-format metric fmt-ratio) v) " — " (spike-events events))))
      (when (> (count spikes) spikes-shown)
        (println (str "    … and " (- (count spikes) spikes-shown) " more " (name metric)
                      " spikes nearer its p50 — the Machine page lists them all"))))))

(def ^:private top-consumers 25)

(defn- print-owners [{:keys [owners]}]
  (section (str "Top consumers by owner (" (min top-consumers (count owners)) " of " (count owners) " units)")
    (table ["owner" "workstream" "mem now" "peak" "mean mem window" "CPU window" "CPU life"
            "read window" "written window" "read" "written" "connections"]
           (for [{:keys [owner workstream mem-now mem-peak mem-mean-window cpu-seconds-window cpu-seconds
                         io-read-window io-write-window io-read io-write] :as row}
                 (take top-consumers owners)]
             [(owner-label owner) (if workstream (str/join "/" workstream) "")
              (fig mem-now fmt-bytes) (fig mem-peak fmt-bytes) (fig mem-mean-window fmt-bytes)
              (fig cpu-seconds-window fmt-secs) (fig cpu-seconds fmt-secs)
              (fig io-read-window fmt-bytes) (fig io-write-window fmt-bytes)
              (fig io-read fmt-bytes) (fig io-write fmt-bytes)
              (if (contains? row :connections)
                (str (fig (:connections row) str) " of " (fig (:max-connections row) str))
                "")]))))

(defn- print-live-sessions [{:keys [live-sessions]}]
  (section "Live sessions and their service scopes (read each with systemctl --user status <unit>)"
    (rows-of live-sessions
             (fn [rows]
               (if (empty? rows)
                 (println "  no session is live")
                 (doseq [{:keys [project session instance-id scopes]} rows]
                   (println (str "  " project "/" session " (" instance-id ")"))
                   (if (empty? scopes)
                     (println "    no live service scope of it is in the store")
                     (doseq [{:keys [unit mem-now]} scopes]
                       (println (str "    " unit "  " (fig mem-now fmt-bytes)))))))))))

(defn- rollup-rows [rows key-label]
  (table ["" "units" "mem now" "largest peak" "CPU" "read" "written" "mean mem"]
         (for [{:keys [units mem-now largest-unit-peak cpu-seconds io-read io-write mean-mem] :as r} rows]
           [(key-label r) units (fig mem-now fmt-bytes) (fig largest-unit-peak fmt-bytes) (fig cpu-seconds fmt-secs)
            (fig io-read fmt-bytes) (fig io-write fmt-bytes) (fig mean-mem fmt-bytes)])))

(defn- print-rollups [{:keys [rollups]}]
  (section "By workstream"
    (rows-of (:workstreams rollups)
             #(rollup-rows % (fn [{:keys [key title stage]}]
                               (str (str/join "/" key) (when title (str " " title)) (when stage (str " · " (name stage))))))))
  (section "By lane" (rollup-rows (:lanes rollups) (comp name :key)))
  (section "By stage" (rows-of (:stages rollups) #(rollup-rows % (comp name :key)))))

(defn- print-members [{:keys [jvms databases]}]
  (section "JVMs"
    (if (empty? jvms)
      (println "  no JVM is running")
      (table ["owner" "pid" "heap used" "heap cap" "GC" "threads" "metaspace" "memory"]
             (for [{:keys [owner label figures]} jvms]
               [(owner-label owner) label (fig (:heap-used figures) fmt-bytes) (fig (:heap-capacity figures) fmt-bytes)
                (fig (:gc-seconds figures) fmt-secs) (fig (:threads figures) str)
                (fig (:metaspace-used figures) fmt-bytes) (fig (:mem-now figures) fmt-bytes)]))))
  (section "Databases"
    (if (empty? databases)
      (println "  no database is running")
      (table ["cluster" "database" "size" "memory"]
             (for [{:keys [owner label figures]} databases]
               [(owner-label owner) label (fig (:size figures) fmt-bytes) (fig (:mem-now figures) fmt-bytes)])))))

(defn- print-landed [{:keys [landed]}]
  (section "The cost of each landed change"
    (rows-of landed
             (fn [rows]
               (if (empty? rows)
                 (println "  nothing has landed")
                 (table ["since" "landed" "change" "workstream" "units" "CPU" "read" "written" "largest peak" "mean mem" "disk"]
                        (for [{:keys [from at landed-as landing-title title project ws-id units cpu-seconds io-read io-write
                                      largest-unit-peak mean-mem disk grain]} rows]
                          [(clock from) (clock at) (str landed-as (when landing-title (str " " landing-title)))
                           (str project "/" ws-id (when title (str " " title))) units
                           (str (fig cpu-seconds fmt-secs) (when grain (str " ·" (note! grain))))
                           (fig io-read fmt-bytes) (fig io-write fmt-bytes)
                           (fig largest-unit-peak fmt-bytes) (fig mean-mem fmt-bytes) (fig disk fmt-bytes)])))))))

(defn- duration [ms]
  (cond (nil? ms) "never seen"
        (< ms 7200000) (str (quot ms 60000) " min")
        (< ms 172800000) (str (quot ms 3600000) " h")
        :else (str (quot ms 86400000) " days")))

(defn- print-waste [{:keys [waste gate]}]
  (section "Idle and resident (offered, never stopped)"
    (rows-of (:idle waste)
             (fn [rows]
               (if (empty? rows)
                 (println "  no session is idle past the declared period")
                 (table ["session" "service scopes now" "repl RSS (fleet)" "idle"]
                        (for [{:keys [project session mem repl-rss idle-ms]} rows]
                          [(str project "/" session) (fig mem fmt-bytes) (fig repl-rss fmt-bytes) (duration idle-ms)]))))))
  (section "Memory admission"
    (if-not gate
      (println "  the memory gate could not be read")
      (do (println (str "  " (if (:measured? gate) "measured" (str "unmeasured — cannot read " (str/join " or " (map name (sort (:unmeasured gate))))))
                        (when-let [b (:available-bytes gate)] (str " · " (proc/human-bytes b) " available"))
                        (when-let [pr (:pressure gate)] (format " · memory pressure %.1f%%" (double pr)))
                        " · " (count (:leases gate)) " leases · " (count (:waiters gate)) " waiting"))
          (doseq [{:keys [kind cost-bytes holder nested-in]} (:leases gate)]
            (println (str "  lease " (name kind) " " (if cost-bytes (proc/human-bytes cost-bytes) "first measurement")
                          " pid " holder (when nested-in (str " nested in " nested-in)))))
          (doseq [{:keys [kind priority holder nested-in]} (:waiters gate)]
            (println (str "  waiting " (name kind) " priority " priority " pid " holder
                          (when nested-in (str " nested in " nested-in))))))))
  (section "Spent on failed or redone work"
    (println (str "  CPU of run scopes whose turn failed or was cancelled, and of agents of review loops that ended interrupted or failed: "
                  (fig (:failed-or-redone-cpu waste) fmt-secs)))
    (rows-of (:failed-or-redone waste)
             (fn [rows]
               (when (seq rows)
                 (table ["owner" "why" "CPU"]
                        (for [{:keys [owner why cpu-seconds]} rows] [(owner-label owner) why (fig cpu-seconds fmt-secs)])))))))

(defn- print-saturation [{:keys [saturation]}]
  (section "Saturation"
    (println (str "  CPU busy " (fig (:cpu-busy saturation) fmt-pct)
                  " · load per core " (fig (:load-per-core saturation) fmt-ratio)
                  (str/join (for [[k f] (sort-by key (:psi saturation))] (str " · " (name k) " " (fig f fmt-pct))))))
    (println (str "  turn queue wait " (fig (:turn-queue-wait saturation) fmt-secs)
                  " · admission wait " (fig (:admission-wait saturation) fmt-secs)
                  " · slot occupancy " (fig (:slot-occupancy saturation) fmt-pct)))
    (when-let [c (seq (:concurrency saturation))]
      (println (str "  live run and agent scopes: "
                    (str/join ", " (for [[t n] (take-last 12 c)] (str n " at " (clock t)))))))
    (println "  trigger runs in the window:")
    (rows-of (:trigger-waits saturation)
             (fn [rows]
               (if (empty? rows)
                 (println "  none fired")
                 (table ["run" "trigger" "fired" "wait" "run time"]
                        (for [{:keys [project id trigger fired-at wait run-time]} rows]
                          [(str project "/" id) trigger (clock fired-at) (fig wait fmt-secs) (fig run-time fmt-secs)])))))))

(defn- print-unattributed [{:keys [unattributed malformed]}]
  (section "Unattributed"
    (println (str "  " (:units unattributed) " units whose name says no owner: memory now "
                  (fig (:mem-now unattributed) fmt-bytes) " · CPU " (fig (:cpu-seconds unattributed) fmt-secs))))
  (when (seq malformed)
    (section "Left out"
      (doseq [{:keys [source why]} malformed] (println (str "  " source " — " why))))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  print-model
  "Print machine model `m` as text, every section the Machine page shows."
  [m]
  (if-let [why (:unreadable m)]
    (println "The machine could not be read:" why)
    (do
      (println (str "Machine · window " (name (:window m)) " · computed " (clock (:at m)) " · read from "
                    (case (:tier m) :raw "raw points" :1m "1-minute buckets" :1h "hour buckets")
                    (when-let [f (:store-from m)]
                      (str " · measured since " (clock f)
                           (when (not= f (:store-begun-by m)) (str "–" (clock (:store-begun-by m))))))))
      (println "≈ marks a partial figure and — an unavailable one; the notes under each section say why.")
      (doseq [f [print-host print-trends print-owners print-live-sessions print-rollups print-members
                 print-landed print-waste print-saturation print-unattributed]]
        (f m)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  show-cmd
  "bb nido:machine:show [:window 1h|24h|7d] — the machine model of the window as text: computed
   once, from the store, nido's records, the fleet's snapshot and the gate's status."
  [& args]
  (let [[_ {:keys [window]}] (task-args/split-args args)
        w (keyword (or (some-> window str (str/replace #"^:" "")) "1h"))]
    (if-not (machine/windows w)
      (do (binding [*out* *err*] (println "A window is 1h, 24h or 7d — not" (pr-str window)))
          (System/exit 2))
      (let [fleet (try (let [rows (fleet/snapshot)] {:readable? (fleet/signals-ok? rows) :rows rows})
                       (catch Throwable _ nil))
            gate (try (admission/status) (catch Throwable _ nil))
            root (str (fs/path (core/nido-home) "metrology"))]
        (print-model (machine/model (machine/gather root (System/currentTimeMillis) w {:fleet fleet :gate gate})))))))
