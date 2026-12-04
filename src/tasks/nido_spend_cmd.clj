(ns tasks.nido-spend-cmd
  "`bb nido:spend:show` — where nido's work spent tokens and wall clock, for an agent or a person
   without the dashboard.

     bb nido:spend:show                                  the last day, every workstream
     bb nido:spend:show :days 7                          the last seven days
     bb nido:spend:show :from 2026-12-01 :to 2026-12-03  a date range (UTC days, :to inclusive)
     bb nido:spend:show :project nido :ws ws-…           one workstream
     bb nido:spend:show :compare ws-a,ws-b               two workstreams side by side
     bb nido:spend:show :compare 2026-12-01..2026-12-02,2026-12-03..2026-12-04   two date ranges

   It prints the SpendModel `nido.coordinator.view.spend/model` answers — every section the Spend
   page shows, each partial or unavailable figure saying why — and computes no figure of its own.

   Ends in -cmd because its path, nido:spend, would otherwise pair with no production namespace."
  (:require
   [clojure.string :as str]
   [nido.coordinator.view.spend :as spend]
   [nido.platform.core :as core]
   [nido.platform.task-args :as task-args]))

(def ^:private day-ms 86400000)

(defn- day-start [d]
  (try (.toEpochMilli (.toInstant (.atStartOfDay (java.time.LocalDate/parse (str d)) java.time.ZoneOffset/UTC)))
       (catch Exception _
         (throw (ex-info (str "A date is YYYY-MM-DD — not " (pr-str d)) {:date d})))))

(defn- range-of
  "`a..b` as a Span, `b` inclusive."
  [s]
  (let [[a b] (str/split (str s) #"\.\." 2)]
    (when-not b (throw (ex-info (str "A range is FROM..TO — not " (pr-str s)) {:range s})))
    {:from (day-start a) :to (+ (day-start b) day-ms)}))

(defn- window-opts
  "The gather options a command line's options ask for at `now`: its window — :from/:to dates,
   :days back from now, or the last day — subject and comparison."
  [{:keys [from to days project ws compare]} now]
  (let [[f t] (cond
                from [(day-start from) (if to (+ (day-start to) day-ms) now)]
                days [(- now (* (long days) day-ms)) now]
                :else [(- now day-ms) now])
        cmp   (when compare
                (let [[a b :as parts] (str/split (str compare) #",")]
                  (when-not (= 2 (count parts))
                    (throw (ex-info "A comparison names two subjects, comma-separated" {:compare compare})))
                  (if (str/includes? a "..")
                    {:ranges [(range-of a) (range-of b)]}
                    {:workstreams [a b]})))
        [f t] (if-let [rs (:ranges cmp)]
                [(apply min f (map :from rs)) (apply max t (map :to rs))]
                [f t])]
    (cond-> {:from f :to t}
      project (assoc :project (str project))
      ws      (assoc :ws (str ws))
      cmp     (assoc :compare cmp))))

;; ── text ─────────────────────────────────────────────────────────────────────

(defn- n->str [n] (if (integer? n) (format "%,d" n) (str n)))

(defn- fig
  "A SpendFigure as text: its number, or why it is partial or unavailable."
  [f & [fmt]]
  (let [fmt (or fmt n->str)]
    (cond
      (number? f)         (fmt f)
      (:unavailable f)    (str "— (" (:unavailable f) ")")
      (contains? f :value) (str (fmt (:value f)) " (partial: " (:partial f) ")")
      :else               (pr-str f))))

(defn- dur [ms]
  (let [s (quot (long ms) 1000)]
    (cond (< s 120) (str s "s")
          (< s 7200) (str (quot s 60) "m")
          :else (format "%dh%02dm" (quot s 3600) (quot (mod s 3600) 60)))))

(defn- iso [ms] (when ms (str (java.time.Instant/ofEpochMilli ms))))

(defn- tokens-lines
  "SpendTokens as one line per kind and model, `indent` before each."
  [indent toks]
  (if (empty? toks)
    [(str indent "no spend")]
    (for [[[k m] f] (sort-by (fn [[[k m]]] [(.indexOf ^java.util.List spend/token-kinds k) m]) toks)]
      (str indent (format "%-12s %-28s " (name k) m) (fig f)))))

(defn- wall-lines [indent {:keys [span working waiting neither admission]}]
  [(str indent "span " (fig span dur) " · working " (fig working dur) " · waiting on a person "
        (fig waiting dur) " · neither " (fig neither dur))
   (str indent "admission wait — (" (:unavailable admission) ")")])

(defn- owner-str [{:keys [role] :as o}]
  (str (name role)
       (case role
         :operator     (str " of " (:clutch o))
         :unattributed (str " — " (:why o))
         :run          (str " · " (:project o) " run " (:run o) " (" (:trigger o) ") turn " (:turn o))
         (str " · " (:project o) "/" (:ws o)
              (cond (:turn o) (str " turn " (:turn o))
                    (:loop o) (str " loop " (:loop o) " launch " (:launch o))
                    (:session o) (str " session " (:session o))
                    (:parent o) (str " of " (:parent o) " (" (:agent-type o) ")"))))))

(defn- section [title] (str "\n── " title " ──"))

(defn- render
  "SpendModel `m` as lines of text: every section the Spend page shows."
  [{:keys [window since conversations workstreams runs operator unattributed days compare unreadable]}]
  (vec
   (concat
    [(str "Spend " (iso (:from window)) " → " (iso (:to window)) " · tier " (name (:tier window)))
     (if since
       (str "agent series kept since " (iso since))
       "agent series: not begun — no :agents pass has run on this machine")]
    (when (seq unreadable)
      (cons (section "could not be read")
            (map #(str "  " (:source %) " — " (:why %)) unreadable)))
    [(section "operator (clutch-wide)")]
    (tokens-lines "  " (:tokens operator))
    [(section "unattributed")]
    (tokens-lines "  " (:tokens unattributed))
    (when (seq runs)
      (cons (section "trigger runs")
            (mapcat (fn [{:keys [project run trigger tokens]}]
                      (cons (str "  " project " · " trigger " · run " run) (tokens-lines "    " tokens)))
                    runs)))
    (mapcat (fn [{:keys [project ws tokens by-stage by-role by-turn wall-clock waste]}]
              (concat
               [(section (str project "/" ws))]
               (tokens-lines "  " tokens)
               ["  wall clock"] (wall-lines "    " wall-clock)
               (mapcat (fn [[s t]] (cons (str "  stage " (name s)) (tokens-lines "    " t))) (sort-by (comp name key) by-stage))
               (mapcat (fn [[r t]] (cons (str "  role " (name r)) (tokens-lines "    " t))) (sort-by (comp name key) by-role))
               (mapcat (fn [[tn t]] (cons (str "  turn " tn) (tokens-lines "    " t))) (sort-by key by-turn))
               (when (seq waste)
                 (cons "  repeated or wasted"
                       (mapcat (fn [{:keys [why ref tokens wall-ms]}]
                                 (cons (str "    " (name why) " " ref " · wall " (fig wall-ms dur))
                                       (tokens-lines "      " tokens)))
                               waste)))))
            workstreams)
    [(section "conversations")]
    (mapcat (fn [{:keys [unit owner started-at busy-ms tokens]}]
              (cons (str "  " unit " · " (owner-str owner) " · began " (or (iso started-at) "—")
                         " · busy " (fig busy-ms dur))
                    (tokens-lines "    " tokens)))
            conversations)
    [(section "daily")]
    (mapcat (fn [{:keys [project day tokens working-ms]}]
              (cons (str "  " day " " project " · working " (fig working-ms dur))
                    (tokens-lines "    " tokens)))
            days)
    (when compare
      (cons (section "comparison")
            (mapcat (fn [{:keys [subject tokens wall-clock waste-tokens]}]
                      (concat
                       [(str "  " (if (:ws subject) (:ws subject) (str (iso (:from subject)) " → " (iso (:to subject)))))]
                       (tokens-lines "    " tokens)
                       (wall-lines "    " wall-clock)
                       ["    repeated or wasted"] (tokens-lines "      " waste-tokens)))
                    (:sides compare)))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  show-cmd
  "bb nido:spend:show [:project p] [:ws id] [:from d :to d | :days n] [:compare ws|range] — the
   spend model as text: every section the Spend page shows, each partial or unavailable figure
   saying why."
  [& args]
  (let [[_ opts] (task-args/split-args args #{:project :ws :from :to :compare})
        now (System/currentTimeMillis)
        m   (spend/model (spend/gather (str (core/nido-home)) now (window-opts opts now)))]
    (doseq [l (render m)] (println l))))
