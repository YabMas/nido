(ns nido.proto.readings.holds
  "R4 item 10b: start-failure holds as r3-results item 3 designs them, as relations.

   A failed start is held — its session stays failed until other code runs — when a recovery
   phoned it home as a nido defect under a release built from the same source as the release the
   clutch runs now, and nothing settled it (`nido.coordinator.source.start-failures/held`, read by
   the board row's failure card through `work/held-start?`). As relations:

   - `:start-failure {failure project session own-recovery}` — the clutch kept a failed start
     (journal :start-failure records); a failure of a recovery's own session (`own-recovery`,
     `reading.recovery/own-start?`) is never owed, so `:owable-failure` selects the others;
   - `:failure-settled {failure}` — a recovery restored or withdrew it, or one naming it closed or
     was dismissed (`discharged-ids`);
   - `:failure-phoned {failure source}` — a recovery's :session-phoned-home names it, under the
     source of the release it names (`release-source`);
   - `:running-release {clutch source}` — the release the clutch runs, a core fact at start;
   - `:phoned-under-running` = failure-phoned ⋈ running-release on source;
   - `:failure-held` = start-failure ⋈ phoned-under-running on failure, ⋉̸ failure-settled;
   - `:held-start` per [project session]: some failure of it is held;
   - `:unit-held-start` = the unit's RECORDED session name (`:unit-session`) ⋈ held-start — what
     the board row's card reads, by the unit, never by a session name it derives.

   Two checks, labelled as what they are:
   - SIMULATED (`scenario`): no copy holds an owed failure, so random scenarios over the base
     relations (failures kept, phoned home under one release or another, settled, the running
     release changed, a failure of a recovery's own session kept, a kept failure retracted) are
     stepped through the engine, and after every step `:held-start` is
     compared, for every [project session], with today's `start-failures/held` over recoveries
     built from the same scenario. It checks the relational statement of the rule against today's
     code on inputs the copies do not have; it does not check the translation from the records.
   - ON A COPY (`on-copy`): the copy's own records translated into the base relations — its kept
     failures, its recoveries' settled and phoned-home failures and the holds a split kept, the
     release its core recorded at its start — and `:held-start` compared with today's
     `held-start?` reading for every [project session] a kept failure names; and every live
     workstream's units posted as `:unit-session` under the session name the unit records, or the
     name derived from its cwd where it records none (`provision/unit-session-name`, what
     `work/held-start?` keys by), `:unit-held-start` against today's `work/held-start?` per unit."
  (:require [clojure.string :as str]
            [nido.coordinator.reading.recovery :as recovery]
            [nido.coordinator.source.start-failures :as sf]
            [nido.coordinator.work :as work]
            [nido.core.provision :as provision]
            [nido.core.local :as local]
            [nido.core.store :as store]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.log :as log]
            [nido.libraries.murmur.vocab :as mv]
            [nido.proto.readings.oracle :as oracle]))

;; ── the declaration ──────────────────────────────────────────────────────────

(defn owable? [row] (not (:own-recovery row)))

(defn held-start-row
  "`:held-start`'s group function: the [project session] holds while any failure of it is held."
  [{:keys [project session]} {:keys [held]}]
  (when (seq held) [{:project project :session session}]))

(def declaration
  {:base {:start-failure {:key [:failure] :attrs {:failure :string :project :string :session [:maybe :string]
                                                    :own-recovery :boolean}}
          :failure-settled {:key [:failure] :attrs {:failure :string}}
          :failure-phoned {:key [:failure :source] :attrs {:failure :string :source :string}}
          :running-release {:key [:clutch] :attrs {:clutch :string :source :string}}
          :unit-session {:key [:ws :unit] :attrs {:ws :string :unit :string :project :string :session :string}}}
   :derived
   {;; a failure of a recovery's own session is never owed (`reading.recovery/own-start?`)
    :owable-failure {:select {:from :start-failure :where `owable?}}
    :phoned-under-running {:join {:left :failure-phoned :right :running-release :on [[:source :source]]
                                  :bounded {:left 4096 :right 1}}
                           :key [:failure :source]}
    :failure-kept-phoned {:join {:left :owable-failure :right :phoned-under-running :on [[:failure :failure]]
                                 :bounded {:right 64}}
                          :key [:failure :source]}
    :failure-held {:anti-join {:left :failure-kept-phoned :right :failure-settled :on [[:failure :failure]]
                               :bounded {:left 64}}}
    :held-start {:group [:project :session] :key [:project :session] :fn `held-start-row
                 :reads {:held {:rel :failure-held :by [:project :session] :bounded 4096}}}
    :unit-held-start {:join {:left :unit-session :right :held-start :on [[:project :project] [:session :session]]
                             :bounded {:left 4096}}
                      :key [:project :session :ws :unit]}}})

(defn- vocab []
  (let [r (mv/vocabulary declaration)]
    (or (:ok r) (throw (ex-info (str "the holds vocabulary is refused: " (pr-str r)) r)))))

(defn- engine-over [v]
  (let [lg (log/in-memory v)]
    {:log lg :e (engine/engine {:log lg :vocab v :policies {}})}))

(defn- apply! [{:keys [log e]} changes]
  (let [a (log/append! log changes)]
    (when (:failed a) (throw (ex-info "append failed" a)))
    (let [r (engine/step! e)]
      (when (:failed r) (throw (ex-info "step failed" r))))))

(defn- held-pairs
  "The [project session] pairs `:held-start` holds — a failure kept with no session names no
   session a unit could be in, and today's reading asks of none, so it is left out."
  [e]
  (into #{} (comp (filter :session) (map (juxt :project :session))) (vals (:ok (engine/read-rel e :held-start)))))

;; ── today's rule, over recoveries built from the same inputs ─────────────────

(defn today
  "Today's held [project session] pairs: for each pair a kept failure names, `start-failures/held`
   over the failures owed (kept, not discharged — `discharged-ids` over `recoveries`), as
   `work/held-start?` asks it, under the running release `release`."
  [kept recoveries release]
  (let [discharged (sf/discharged-ids recoveries)
        kept (remove recovery/own-start? kept)]
    (into #{} (for [[[p s] fs] (group-by (juxt :project :session) kept)
                    :let [ids (map :id (remove #(discharged (:id %)) fs))]
                    :when (and s (seq (sf/held recoveries (vec ids) release)))]
                [p s]))))

;; ── the simulated scenarios ──────────────────────────────────────────────────

(def ^:private releases
  ["20261201-100000-aaaa1111" "20261202-100000-bbbb2222" "20261203-100000-aaaa1111" nil])

(defn scenario
  "SIMULATED. `n` random steps (seeded by `seed`) over the base relations, each compared with
   today's rule. Answers the steps, how many pairs were held at some step, and every disagreement."
  [seed n]
  (let [rng (java.util.Random. seed)
        pick (fn [xs] (nth xs (.nextInt rng (count xs))))
        v (vocab)
        en (engine-over v)
        projects ["brian" "fukan"] sessions ["s1" "s2" "s3" nil]
        st (volatile! {:kept [] :settled #{} :phoned [] :release nil :i 0})
        out (volatile! {:steps 0 :held-steps 0 :max-held 0 :disagree [] :events {}})]
    (dotimes [_ n]
      (let [{:keys [kept release]} @st
            ev (if (empty? kept) :keep (pick [:keep :keep :keep-own :phone :phone :phone :settle :release :drop]))
            changes
            (case ev
              (:keep :keep-own)
              (let [id (str "f" (:i (vswap! st update :i inc)))
                    own? (= ev :keep-own)
                    f (cond-> {:id id :project (pick projects) :session (pick sessions)}
                        ;; a failure of a recovery's own session, as the source keeps it
                        own? (assoc :origin {:source-type :session-failure}))]
                (vswap! st update :kept conj f)
                [{:op :assert :rel :start-failure :key [id]
                  :row {:failure id :project (:project f) :session (:session f) :own-recovery own?}}])
              ;; a kept failure no longer kept (its record gone)
              :drop (let [f (pick kept)]
                      (vswap! st update :kept (fn [k] (vec (remove #(= (:id f) (:id %)) k))))
                      [{:op :retract :rel :start-failure :key [(:id f)]}])
              :phone (let [f (pick kept) r (pick (butlast releases))
                           src (sf/release-source r)]
                       (vswap! st update :phoned conj {:failures [(:id f)] :release r})
                       [{:op :assert :rel :failure-phoned :key [(:id f) src] :row {:failure (:id f) :source src}}])
              :settle (let [f (pick kept)]
                        (vswap! st update :settled conj (:id f))
                        [{:op :assert :rel :failure-settled :key [(:id f)] :row {:failure (:id f)}}])
              :release (let [r (pick releases)]
                         (vswap! st assoc :release r)
                         (if r
                           [{:op :assert :rel :running-release :key ["c"] :row {:clutch "c" :source (sf/release-source r)}}]
                           (if release [{:op :retract :rel :running-release :key ["c"]}] []))))]
        (when (seq changes) (apply! en changes))
        (let [{:keys [kept settled phoned release]} @st
              ;; recoveries as `start-failures/recoveries` answers them: one holding what was
              ;; phoned home, one settling what was settled
              recs [{:settled settled :entries {:session-phoned-home phoned}}]
              want (today kept recs release)
              got (held-pairs (:e en))]
          (vswap! out #(cond-> (-> % (update :steps inc) (update-in [:events ev] (fnil inc 0))
                                   (update :max-held max (count got)))
                         (seq got) (update :held-steps inc)
                         (not= want got) (update :disagree (fn [d] (cond-> d (< (count d) 10)
                                                                    (conj {:step (:steps %) :event ev :today want :engine got})))))))))
    (assoc @out :seed seed :disagreements (count (:disagree @out)))))

;; ── on a copy ────────────────────────────────────────────────────────────────

(defn on-copy
  "The copy's own records as the base relations, and `:held-start` against today's reading for
   every [project session] a kept failure names. Read with every core request answered from the
   copy's store at its head, the release its core recorded included."
  [home]
  (let [s (oracle/open-at (str home "/core/core.db") nil)]
    (try
      (with-redefs [local/answer (oracle/whole-answer s)]
        (let [recs (sf/recoveries-in-core)
              kept (sf/kept-index)
              release (sf/running-release)
              owed (sf/owed-index recs)
              phoned (recovery/phoned (mapcat #(get-in % [:entries :session-phoned-home]) recs))
              settled (sf/discharged-ids recs)
              v (vocab)
              en (engine-over v)
              changes (concat
                       (for [f kept :when (and (:id f) (:project f))]
                         {:op :assert :rel :start-failure :key [(:id f)]
                          :row {:failure (:id f) :project (str (:project f)) :session (some-> (:session f) str)
                                :own-recovery (recovery/own-start? f)}})
                       (for [id settled] {:op :assert :rel :failure-settled :key [id] :row {:failure id}})
                       (for [[f src] phoned :when src] {:op :assert :rel :failure-phoned :key [f src] :row {:failure f :source src}})
                       (when release
                         [{:op :assert :rel :running-release :key ["c"] :row {:clutch "c" :source (sf/release-source release)}}]))
              _ (apply! en (vec changes))
              ;; today's, as `work/held-start?` asks it, per [project session]
              pairs (distinct (keep #(when (:session %) [(str (:project %)) (str (:session %))]) kept))
              want (into #{} (filter (fn [[p sn]]
                                       (let [ids (->> owed (filter #(and (= p (str (:project %))) (= sn (str (:session %))))) (map :id))]
                                         (seq (sf/held recs (vec ids) release))))
                                     pairs))
              got (held-pairs (:e en))
              ;; every live workstream's units, by the session name the unit records, else the one
              ;; derived from its unit and cwd (`provision/unit-session-name` — what
              ;; `work/held-start?` keys by), posted as :unit-session
              units (for [k (oracle/workstream-keys s)
                          :let [[p id] (str/split k #"/" 2) st (store/state s k)]
                          u (vals (:units st))]
                      {:ws k :project p :unit (:id u) :cwd (get-in u [:session :cwd])
                       :derived (provision/unit-session-name u)
                       :recorded (get-in u [:session :name])
                       :cwd-derived (provision/session-name {:unit (:id u) :cwd (get-in u [:session :cwd])})})
              _ (apply! en (vec (for [u units]
                                  {:op :assert :rel :unit-session :key [(:ws u) (:unit u)]
                                   :row {:ws (:ws u) :unit (:unit u) :project (:project u) :session (:derived u)}})))
              per-unit-engine (into #{} (map (juxt :ws :unit)) (vals (:ok (engine/read-rel (:e en) :unit-held-start))))
              per-unit-today (into #{} (keep #(when (#'work/held-start? (keyword (:project %)) (:derived %)) [(:ws %) (:unit %)]))
                                   units)
              kept-sessions (into #{} (keep #(when (:session %) [(str (:project %)) (str (:session %))])) kept)
              unit-names (into #{} (map (juxt :project :derived)) units)]
          {:units {:count (count units)
                   :with-cwd (count (filter :cwd units))
                   :recorded-name (count (filter :recorded units))
                   :recorded-equals-cwd-derived (count (filter #(and (:recorded %) (= (:recorded %) (:cwd-derived %))) units))
                   :examples (vec (take 3 (map #(select-keys % [:unit :cwd-derived :recorded]) (filter :recorded units))))
                   :kept-failure-sessions (count kept-sessions)
                   :kept-failures-naming-a-unit (count (filter unit-names kept-sessions))
                   :held-per-unit {:today (count per-unit-today) :engine (count per-unit-engine)
                                   :agree (= per-unit-today per-unit-engine)}}
           :release release :kept (count kept) :owed (count owed) :settled (count settled)
           :phoned-pairs (count phoned) :pairs (count pairs)
           :today-held (count want) :engine-held (count got)
           :agree (and (= want got) (= per-unit-today per-unit-engine))
           :disagree (vec (take 10 (concat (map #(vector :today-only %) (remove got want))
                                            (map #(vector :engine-only %) (remove want got)))))}))
      (finally (store/close s)))))
