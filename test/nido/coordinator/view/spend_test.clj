(ns nido.coordinator.view.spend-test
  (:require
   [clojure.java.io]
   [clojure.string]
   [clojure.test :refer [deftest is testing]]
   [clojure.walk]
   [babashka.fs]
   [malli.core :as m]
   [nido.coordinator.record.records]
   [nido.coordinator.record.session-events]
   [nido.coordinator.record.turns]
   [nido.coordinator.record.workstream]
   [nido.metrology.sample]
   [nido.metrology.store]
   [nido.platform.project]
   [nido.coordinator.view.spend :as spend]))

(def ^:private min 60000)
(def ^:private t0 1800000000000) ; on a minute boundary

(defn- at [n] (+ t0 (* n min)))

(defn- conv
  "An agent conversation whose counters read `pts` ([minute input busy-ms] …) at those passes."
  [id pts & {:as more}]
  (let [c (merge {:kind :conversation :unit (str "agent/claude/" id) :provider :claude :conversation id
                  :first-message-at (+ (at 0) 1000) :dir nil :before nil
                  :points (mapv (fn [[n in busy]] {:at (at n) :tokens {[:input "m"] in} :busy-ms busy}) pts)}
                 more)]
    (if (= :subagent (:kind c)) (dissoc c :dir) c)))

(defn- input [& {:as more}]
  (merge {:window {:from t0 :to (at 10) :tier :raw}
          :since (- t0 (* 60 min))
          :passes (mapv at (range -1 10))
          :conversations [] :clutches [{:name "mothership" :operator-dir "/h/operator"}]
          :turns [] :loops [] :launches [] :sessions [] :ledgers {}
          :unreadable []}
         more))

(defn- tokens-of [m pred] (get-in (some #(when (pred %) %) (:conversations m)) [:tokens [:input "m"]]))

;; ── owner-of, for each kind of conversation ─────────────────────────────────

(def ^:private facts
  {:turns    {"c-cond" {:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t1" :unit nil}
              "c-seat" {:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t2" :unit "u1"}}
   :launches {"c-judge" {:loop "L1" :launch "x1" :role :review-judge}}
   :loops    {"L1" {:loop "L1" :project "nido" :ws "ws-2" :kind :design}}
   :sessions {"c-person" {:conversation "c-person" :cwd "/w"
                          :owner {:kind :session :project "nido" :ws "ws-3" :session "s"}}
              "c-else-op" {:conversation "c-else-op" :cwd "/h/operator" :owner {:kind :none}}
              "c-else"   {:conversation "c-else" :cwd "/tmp" :owner {:kind :none}}}
   :clutches [{:name "mothership" :operator-dir "/h/operator"} {:name "brian" :operator-dir "/d/operator"}]
   :parents  {"c-seat" {:role :seat :project "nido" :ws "ws-1" :turn "t2"}
              "c-op"   {:role :operator :clutch "mothership"}
              "c-none" {:role :unattributed :why "x"}}})

(defn- owner [c] (spend/owner-of c facts))

(deftest owner-of-joins-each-kind-of-conversation-by-the-record-that-names-it
  (is (= {:role :conductor :project "nido" :ws "ws-1" :turn "t1"} (owner {:kind :conversation :conversation "c-cond"})))
  (is (= {:role :seat :project "nido" :ws "ws-1" :turn "t2"} (owner {:kind :conversation :conversation "c-seat"})))
  (is (= {:role :review-judge :project "nido" :ws "ws-2" :loop "L1" :launch "x1"}
         (owner {:kind :conversation :conversation "c-judge"})))
  (is (= {:role :person :project "nido" :ws "ws-3" :session "s"} (owner {:kind :conversation :conversation "c-person"})))
  (is (= {:role :operator :clutch "mothership"} (owner {:kind :conversation :conversation "c-op" :dir "/h/operator"}))
      "the operator carries its clutch and no project or workstream")
  (testing "the operator is joined by the directory its agent series names, whichever clutch's it is"
    (is (= {:role :operator :clutch "brian"} (owner {:kind :conversation :conversation "c-x" :dir "/d/operator/sub"})))
    (is (= {:role :operator :clutch "mothership"}
           (owner {:kind :conversation :conversation "c-else-op" :dir "/h/operator"}))
        "a session hook that names no workstream's place does not keep it from the operator")
    (is (= :unattributed (:role (owner {:kind :conversation :conversation "c-y" :dir "/h/operator-not"})))))
  (testing "a subagent takes its parent's workstream as a specialist"
    (is (= {:role :specialist :project "nido" :ws "ws-1" :parent "c-seat" :agent-type "Explore"}
           (owner {:kind :subagent :conversation "c-seat/a1" :parent "c-seat" :agent-type "Explore"}))))
  (testing "a subagent of the operator's or an unattributed parent takes that owner as it stands"
    (is (= {:role :operator :clutch "mothership"}
           (owner {:kind :subagent :conversation "c-op/a1" :parent "c-op" :agent-type "Explore"})))
    (is (= :unattributed (:role (owner {:kind :subagent :conversation "c-none/a" :parent "c-none" :agent-type "x"})))))
  (testing "anything else is unattributed, saying why"
    (is (= :unattributed (:role (owner {:kind :conversation :conversation "c-else"}))))
    (is (string? (:why (owner {:kind :conversation :conversation "nobody"})))))
  (testing "a turn's record wins over a session that ran in the same place"
    (is (= :seat (:role (spend/owner-of {:kind :conversation :conversation "c-seat"}
                                        (assoc-in facts [:sessions "c-seat"] (get-in facts [:sessions "c-person"]))))))))

(deftest operator-spend-is-the-clutch-s-total-and-no-workstream-s
  (let [m (spend/model (input :conversations [(conv "c-op" [[1 100 0] [2 150 0]] :dir "/h/operator")]))]
    (is (= 150 (get-in m [:operator :tokens [:input "m"]])) "placed whole: it began after the pass before its first point")
    (is (empty? (:workstreams m)))
    (is (= 1 (count (:conversations m))) "and it keeps a row of its own")
    (is (= (+ (at 0) 1000) (:started-at (first (:conversations m)))))))

;; ── placement ────────────────────────────────────────────────────────────────

(deftest a-conversation-is-counted-from-the-pass-before-its-first-point
  (testing "one begun after the previous pass is placed whole"
    (is (= 50 (tokens-of (spend/model (input :conversations [(conv "a" [[3 50 0]] :first-message-at (at 2.5))])) some?))))
  (testing "one under way before the first :agents pass keeps its earlier spend out of every window"
    (let [m (spend/model (input :since (at 3) :passes (mapv at (range 3 10))
                                :conversations [(conv "b" [[3 1000 0] [4 1040 0]] :first-message-at (at -500))]))]
      (is (= {:value 40 :partial (str "the agent series began at " (java.time.Instant/ofEpochMilli (at 3))
                                      "; spend before it is in no figure")}
             (tokens-of m some?)))))
  (testing "a conversation with a point before the window is measured from it"
    (is (= 30 (tokens-of (spend/model (input :conversations [(conv "c" [[5 130 0]] :first-message-at (at -90)
                                                                    :before {:at (at -5) :tokens {[:input "m"] 100} :busy-ms 0})]))
                         some?)))))

(defn- hourly-spend
  "Every input token the model spends over the hour bucket `h0`, read from the 1h tier the store
   aggregates `passes` into — [[pass-time {unit {label input-tokens}}] …] — with the series begun
   at `since` and each unit's first message at `first-msg`."
  [h0 since passes first-msg]
  (let [pts (for [[t units] passes
                  [unit by-label] units
                  pt (concat (for [[label n] by-label]
                               {:t t :unit unit :metric :agent/input-tokens :label label :v n})
                             [{:t t :unit unit :metric :agent/busy-ms :v 0}
                              {:t t :unit unit :metric :agent/first-message-ms :v first-msg}])]
              pt)
        bs  (#'nido.metrology.store/aggregate pts 3600000)
        span {:tier :1h :before {}
              :series (update-vals (group-by (juxt :unit :metric :label) bs)
                                   (fn [xs] (mapv #(dissoc % :unit :metric :label) xs)))}
        m (spend/model (input :window {:from h0 :to (+ h0 3600000) :tier :1h}
                              :since since :passes (mapv first passes)
                              :conversations (#'spend/agent-series span h0 (+ h0 3600000))))]
    (reduce + (for [c (:conversations m) [[k _] f] (:tokens c) :when (= :input k)]
                (if (map? f) (:value f) f)))))

(deftest an-hour-bucket-keeps-the-spend-after-the-series-began
  ;; Collection begins at 10:37 inside the 10:00 bucket, which is stamped 10:00; a later pass at
  ;; 10:50 is in it too.
  (let [h0    (* 3600000 (inc (quot t0 3600000)))
        since (+ h0 (* 37 min))
        later (+ h0 (* 50 min))
        early (- since (* 90 min))
        p     "agent/claude/h"
        s     "agent/claude/h/general/x"]
    (testing "one under way before the first pass keeps the spend after that pass"
      (is (= 100 (hourly-spend h0 since [[since {p {"m" 100}}] [later {p {"m" 200}}]] early))))
    (testing "one begun after the first pass is placed whole"
      (is (= 200 (hourly-spend h0 since [[(+ since (* 5 min)) {p {"m" 50}}] [later {p {"m" 200}}]]
                               (+ since (* 3 min))))))
    (testing "a message moving between units that predate the series spends nothing"
      (is (= 0 (hourly-spend h0 since [[since {p {"m" 100} s {"m" 20}}] [later {p {"m" 20} s {"m" 100}}]] early))))
    (testing "a model first used after the first pass is spent whole"
      (is (= 50 (hourly-spend h0 since [[since {p {"a" 100}}] [later {p {"a" 100 "b" 50}}]] early))))))

(deftest a-first-reading-on-an-hour-s-boundary-is-placed-at-its-bucket-s-last-pass
  ;; Read first at 10:00 — the very time its bucket floors to — then at 10:55: on the hour tier
  ;; the bucket's whole spend is placed at its last pass, so a window ending at 10:30 holds none
  ;; of it and one from 10:30 holds all of it.
  (let [h0   (* 3600000 (inc (quot t0 3600000)))
        late (+ h0 (* 55 min))
        u    "agent/claude/h"
        pts  (for [[t n] [[h0 100] [late 300]]
                   pt [{:t t :unit u :metric :agent/input-tokens :label "m" :v n}
                       {:t t :unit u :metric :agent/busy-ms :v 0}
                       {:t t :unit u :metric :agent/first-message-ms :v (- h0 (* 5 min))}
                       {:t t :unit "agent-pass" :metric :agent/pass :v t}]]
               pt)
        span {:tier :1h :before {}
              :series (update-vals (group-by (juxt :unit :metric :label) (#'nido.metrology.store/aggregate pts 3600000))
                                   (fn [xs] (mapv #(dissoc % :unit :metric :label) xs)))}
        mid  (+ h0 (* 30 min))
        spent (fn [from to]
                (let [m (spend/model (input :window {:from from :to to :tier :1h}
                                            :since (- h0 (* 120 min)) :passes [h0 late]
                                            :conversations (#'spend/agent-series span from to)))]
                  (reduce + (for [c (:conversations m) [[k _] f] (:tokens c) :when (= :input k)]
                              (if (map? f) (:value f) f)))))]
    (is (= 0 (spent h0 mid)) "the 10:00 reading is measured from, and no spend is placed at it")
    (is (= 300 (spent mid (+ h0 3600000))) "the bucket's spend, begun after the series, is placed whole at 10:55")))

(defn- moved-message-spend
  "What the model spends when pass 1 reads msg_M in the parent's file alone and pass 2 also finds
   it in its subagent's, which claims it; `parent` is what else the parent's file holds."
  [parent]
  (let [root  (str (babashka.fs/create-temp-dir))
        dir   (babashka.fs/path root "-proj")
        line  (fn [id n] (str "{\"type\": \"assistant\", \"timestamp\": \"2026-12-01T10:00:00.000Z\", "
                              "\"message\": {\"id\": \"" id "\", \"model\": \"m\", \"usage\": {\"input_tokens\": " n "}}}\n"))
        ms    #(.toEpochMilli (java.time.Instant/parse %))
        t1    (ms "2026-12-01T10:05:00Z")
        t2    (ms "2026-12-01T10:06:00Z")
        _     (babashka.fs/create-dirs (babashka.fs/path dir "c" "subagents"))
        sub   (str (babashka.fs/path dir "c" "subagents" "agent-x.jsonl"))
        _     (spit (str (babashka.fs/path dir "c.jsonl")) (apply str (line "msg_M" 100) (map #(apply line %) parent)))
        _     (spit sub (line "msg_S" 5))
        p1    (nido.metrology.sample/agent-points {:claude root} nil t1)
        _     (spit sub (str (line "msg_S" 5) (line "msg_M" 100)))
        p2    (nido.metrology.sample/agent-points {:claude root} nil t2)
        span  {:tier :raw :before {}
               :series (update-vals (group-by (juxt :unit :metric :label) (concat p1 p2))
                                    (fn [ps] (mapv #(select-keys % [:t :v]) ps)))}
        m     (spend/model (input :window {:from (- t1 (* 30 min)) :to (+ t2 min) :tier :raw}
                                  :since (- t1 (* 60 min))
                                  :conversations (#'spend/agent-series span (- t1 (* 30 min)) (+ t2 min))))]
    (reduce + (keep #(get-in % [:tokens [:input "m"]]) (:conversations m)))))

(deftest a-message-read-in-the-parent-and-then-in-a-subagent-is-spent-once
  (testing "the parent's counter drops by what the subagent's rises"
    (is (= 112 (moved-message-spend [["msg_P" 7]]))))
  (testing "the parent's last message under its model moves: its counter reads 0, not its last value"
    (is (= 105 (moved-message-spend [])))))

(deftest a-codex-usage-no-model-named-keeps-its-label-when-a-later-model-is-named
  ;; A token_count before any turn_context is labelled by the conversation's model; a turn_context
  ;; naming another model later must not move it to a second label and count it twice.
  (let [root  (str (babashka.fs/create-temp-dir))
        _     (babashka.fs/create-dirs (babashka.fs/path root "2026"))
        f     (str (babashka.fs/path root "2026" "rollout-2026-12-01T10-00-00-0199aaaa-bbbb-cccc-dddd-eeeeffff0009.jsonl"))
        ms    #(.toEpochMilli (java.time.Instant/parse %))
        t1    (ms "2026-12-01T10:05:00Z")
        t2    (ms "2026-12-01T10:06:00Z")
        lines (fn [& ls] (apply str (map #(str % "\n") ls)))
        meta  "{\"timestamp\": \"2026-12-01T10:00:00.000Z\", \"type\": \"session_meta\", \"payload\": {\"id\": \"0199aaaa-bbbb-cccc-dddd-eeeeffff0009\"}}"
        count "{\"timestamp\": \"2026-12-01T10:00:01.000Z\", \"type\": \"event_msg\", \"payload\": {\"type\": \"token_count\", \"info\": {\"total_token_usage\": {\"total_tokens\": 100}, \"last_token_usage\": {\"input_tokens\": 100, \"output_tokens\": 0}}}}"
        ctx   #(str "{\"timestamp\": \"2026-12-01T10:00:02.000Z\", \"type\": \"turn_context\", \"payload\": {\"model\": \"" % "\"}}")
        _     (spit f (lines meta count (ctx "gpt-a")))
        p1    (nido.metrology.sample/agent-points {:codex root} nil t1)
        _     (spit f (lines meta count (ctx "gpt-a") (ctx "gpt-b")))
        p2    (nido.metrology.sample/agent-points {:codex root} nil t2)
        span  {:tier :raw :before {}
               :series (update-vals (group-by (juxt :unit :metric :label) (concat p1 p2))
                                    (fn [ps] (mapv #(select-keys % [:t :v]) ps)))}
        m     (spend/model (input :window {:from (- t1 (* 30 min)) :to (+ t2 min) :tier :raw}
                                  :since (- t1 (* 60 min))
                                  :conversations (#'spend/agent-series span (- t1 (* 30 min)) (+ t2 min))))]
    (is (= 100 (reduce + (for [c (:conversations m) [[k _] n] (:tokens c) :when (= :input k)] n))))))

(defn- model-over-passes
  "The model over passes a minute apart from 10:05, each run after `steps`' next one changed the
   provider logs under `roots`, the series begun an hour before."
  [roots steps]
  (let [ms    #(.toEpochMilli (java.time.Instant/parse %))
        t1    (ms "2026-12-01T10:05:00Z")
        ts    (map #(+ t1 (* % min)) (range (count steps)))
        pts   (doall (mapcat (fn [step t] (step) (nido.metrology.sample/agent-points roots nil t)) steps ts))
        span  {:tier :raw :before {}
               :series (update-vals (group-by (juxt :unit :metric :label) pts)
                                    (fn [ps] (mapv #(select-keys % [:t :v]) ps)))}]
    (spend/model (input :window {:from (- t1 (* 30 min)) :to (+ (last ts) min) :tier :raw}
                        :since (- t1 (* 60 min))
                        :conversations (#'spend/agent-series span (- t1 (* 30 min)) (+ (last ts) min))))))

(defn- figure-value [f] (if (map? f) (:value f) f))

(defn- spent-by-model
  "The tokens of `kind` the model spends, by model, over `steps`' passes (`model-over-passes`)."
  [roots kind steps]
  (let [m (model-over-passes roots steps)]
    (apply merge-with + {} (for [c (:conversations m) [[k model] n] (:tokens c) :when (= kind k)]
                             {model (figure-value n)}))))

(defn- spent-over-passes
  "Every token of `kind` the model spends over `steps`' passes (`spent-by-model`)."
  [roots kind steps]
  (reduce + 0 (vals (spent-by-model roots kind steps))))

(defn- claude-line
  ([id n] (claude-line id n "m"))
  ([id n model]
   (str "{\"type\": \"assistant\", \"timestamp\": \"2026-12-01T10:00:00.000Z\", \"message\": {\"id\": \"" id "\", "
        (when model (str "\"model\": \"" model "\", ")) "\"usage\": {\"input_tokens\": " n "}}}\n")))

(deftest a-subagent-renamed-late-keeps-what-it-spent-after-the-series-began
  ;; The family began before the first :agents pass (10:04; its messages are stamped 10:00), so
  ;; its first reading is the baseline. At the next pass a late .meta.json renames the subagent's
  ;; unit while it spends 50 more: the renamed unit is read from its family's history, not from
  ;; its own first reading, so those 50 are spent.
  (let [root (str (babashka.fs/create-temp-dir))
        dir  (babashka.fs/path root "-proj")
        sub  (str (babashka.fs/path dir "c" "subagents" "agent-x.jsonl"))
        _    (babashka.fs/create-dirs (babashka.fs/path dir "c" "subagents"))
        _    (spit (str (babashka.fs/path dir "c.jsonl")) (claude-line "msg_P" 7))
        ms   #(.toEpochMilli (java.time.Instant/parse %))
        t1   (ms "2026-12-01T10:05:00Z")
        pts  (doall (mapcat (fn [step t] (step) (nido.metrology.sample/agent-points {:claude root} nil t))
                            [#(spit sub (claude-line "msg_S" 100))
                             #(do (spit (clojure.string/replace sub #"\.jsonl$" ".meta.json") "{\"agentType\": \"Explore\"}")
                                  (spit sub (str (claude-line "msg_S" 100) (claude-line "msg_T" 50))))]
                            [t1 (+ t1 min)]))
        span {:tier :raw :before {}
              :series (update-vals (group-by (juxt :unit :metric :label) pts)
                                   (fn [ps] (mapv #(select-keys % [:t :v]) ps)))}
        m    (spend/model (input :window {:from (- t1 (* 30 min)) :to (+ t1 (* 2 min)) :tier :raw}
                                 :since (- t1 min)
                                 :conversations (#'spend/agent-series span (- t1 (* 30 min)) (+ t1 (* 2 min)))))]
    (is (= 50 (reduce + (for [c (:conversations m) [[k _] f] (:tokens c) :when (= :input k)] (figure-value f)))))))

(deftest a-subagent-renamed-inside-an-hour-bucket-keeps-only-what-it-spent-after-the-series-began
  ;; As above, read from the 1h tier: the family's first pass is 10:05, the renamed unit's first
  ;; 10:06, the bucket's last 10:07. The renamed unit is read at the passes its family's totals
  ;; hold, so its whole standing is not taken for 10:06's spend: the family spent 50.
  (let [root (str (babashka.fs/create-temp-dir))
        dir  (babashka.fs/path root "-proj")
        sub  (str (babashka.fs/path dir "c" "subagents" "agent-x.jsonl"))
        _    (babashka.fs/create-dirs (babashka.fs/path dir "c" "subagents"))
        _    (spit (str (babashka.fs/path dir "c.jsonl")) (claude-line "msg_P" 7))
        ms   #(.toEpochMilli (java.time.Instant/parse %))
        h0   (ms "2026-12-01T10:00:00Z")
        t1   (ms "2026-12-01T10:05:00Z")
        pts  (doall (mapcat (fn [step t] (step) (nido.metrology.sample/agent-points {:claude root} nil t))
                            [#(spit sub (claude-line "msg_S" 100))
                             #(do (spit (clojure.string/replace sub #"\.jsonl$" ".meta.json") "{\"agentType\": \"Explore\"}")
                                  (spit sub (str (claude-line "msg_S" 100) (claude-line "msg_T" 50))))
                             (fn [])]
                            [t1 (+ t1 min) (+ t1 (* 2 min))]))
        span {:tier :1h :before {}
              :series (update-vals (group-by (juxt :unit :metric :label) (#'nido.metrology.store/aggregate pts 3600000))
                                   (fn [xs] (mapv #(dissoc % :unit :metric :label) xs)))}
        m    (spend/model (input :window {:from h0 :to (+ h0 3600000) :tier :1h}
                                 :since (- t1 min) :passes [t1 (+ t1 min) (+ t1 (* 2 min))]
                                 :conversations (#'spend/agent-series span h0 (+ h0 3600000))))
        figs (for [c (:conversations m) [[k _] f] (:tokens c) :when (= :input k)] f)]
    (is (= 50 (reduce + (map figure-value figs))))
    (is (every? #(re-find #"counted spend moved between models or units" (str (:partial %)))
                (filter (comp pos? figure-value) figs))
        "the pass's split between the old unit and the renamed one is approximate")
    (is (every? #(re-find #"the agent series began at" (str (:partial %))) figs)
        "and a unit with none of it counted says the span began before the series")))

(deftest a-claude-message-whose-model-becomes-known-is-spent-once
  (let [root (str (babashka.fs/create-temp-dir))
        f    (str (babashka.fs/path root "-proj" "c.jsonl"))]
    (babashka.fs/create-dirs (babashka.fs/path root "-proj"))
    (is (= 100 (spent-over-passes {:claude root} :input
                                  [#(spit f (claude-line "msg_M" 100 nil))
                                   #(spit f (str (claude-line "msg_M" 100 nil) (claude-line "msg_M" 100 "m")))])))))

(deftest new-spend-keeps-its-model-while-a-counted-message-is-relabelled
  ;; 100 tokens counted under "unknown" become "a"'s at the pass "b" spends 10 new ones: the
  ;; family rose 10, and they are "b"'s — "a"'s counter rose only by what moved into it.
  (let [root (str (babashka.fs/create-temp-dir))
        f    (str (babashka.fs/path root "-proj" "c.jsonl"))]
    (babashka.fs/create-dirs (babashka.fs/path root "-proj"))
    (is (= {"unknown" 100 "b" 10}
           (spent-by-model {:claude root} :input
                           [#(spit f (claude-line "msg_U" 100 nil))
                            #(spit f (str (claude-line "msg_U" 100 nil) (claude-line "msg_U" 100 "a")
                                          (claude-line "msg_B" 10 "b")))])))))

(def ^:private relabel-why #"counted spend moved between models or units, so its split by model and unit is approximate")

(deftest a-pass-that-relabels-counted-spend-marks-its-split-approximate
  ;; The decision on 6e6f4a64: where a relabel and fresh spend coincide, the split between models
  ;; and units is told approximate; the family's total stays as it is.
  (let [root (str (babashka.fs/create-temp-dir))
        f    (str (babashka.fs/path root "-proj" "c.jsonl"))
        _    (babashka.fs/create-dirs (babashka.fs/path root "-proj"))
        m    (model-over-passes {:claude root}
                                [#(spit f (claude-line "msg_U" 100 nil))
                                 #(spit f (str (claude-line "msg_U" 100 nil) (claude-line "msg_U" 100 "a")
                                               (claude-line "msg_B" 10 "b")))])
        figs (mapcat (comp vals :tokens) (:conversations m))]
    (testing "a counter fell (unknown to a) at the pass b spent at: every figure holding it says so"
      (is (seq figs))
      (is (every? #(re-find relabel-why (str (:partial %))) figs))
      (is (every? #(re-find relabel-why (str (:partial %))) (vals (:tokens (first (:days m)))))
          "a day's totals too"))
    (testing "the family's total is unchanged"
      (is (= 110 (reduce + (map figure-value figs))))))
  (testing "a pass that relabels nothing marks nothing"
    (let [root (str (babashka.fs/create-temp-dir))
          f    (str (babashka.fs/path root "-proj" "c.jsonl"))
          _    (babashka.fs/create-dirs (babashka.fs/path root "-proj"))
          m    (model-over-passes {:claude root}
                                  [#(spit f (claude-line "msg_A" 100 "a"))
                                   #(spit f (str (claude-line "msg_A" 100 "a") (claude-line "msg_B" 10 "b")))])]
      (is (= {[:input "a"] 100 [:input "b"] 10} (:tokens (first (:conversations m))))))))

(deftest a-late-subagent-type-coinciding-with-new-spend-marks-the-split-approximate
  ;; A late .meta.json moves the subagent's count to a unit of its type: the old unit's counter is
  ;; carried, not fallen, so the move shows only as the family's counters rising by more than it
  ;; spent — here while the parent spends msg_N at the same pass.
  (let [root (str (babashka.fs/create-temp-dir))
        dir  (babashka.fs/path root "-proj")
        main (str (babashka.fs/path dir "c.jsonl"))
        sub  (str (babashka.fs/path dir "c" "subagents" "agent-x.jsonl"))
        _    (babashka.fs/create-dirs (babashka.fs/path dir "c" "subagents"))
        m    (model-over-passes {:claude root}
                                [#(do (spit main (claude-line "msg_P" 7)) (spit sub (claude-line "msg_S" 30)))
                                 #(do (spit (clojure.string/replace sub #"\.jsonl$" ".meta.json") "{\"agentType\": \"Explore\"}")
                                      (spit main (str (claude-line "msg_P" 7) (claude-line "msg_N" 3))))])
        rows (:conversations m)]
    (is (= 40 (reduce + (for [c rows [_ f] (:tokens c)] (figure-value f)))) "spent once")
    (is (some #(re-find relabel-why (str (:partial %))) (mapcat (comp vals :tokens) rows))
        "the pass's split between the parent and the subagent is approximate")))

(deftest a-subagent-whose-type-arrives-late-is-spent-once
  (let [root (str (babashka.fs/create-temp-dir))
        dir  (babashka.fs/path root "-proj")
        sub  (str (babashka.fs/path dir "c" "subagents" "agent-x.jsonl"))]
    (babashka.fs/create-dirs (babashka.fs/path dir "c" "subagents"))
    (spit (str (babashka.fs/path dir "c.jsonl")) (claude-line "msg_P" 7))
    (is (= 37 (spent-over-passes {:claude root} :input
                                 [#(spit sub (claude-line "msg_S" 30))
                                  #(spit (clojure.string/replace sub #"\.jsonl$" ".meta.json") "{\"agentType\": \"Explore\"}")])))))

(deftest a-subagent-file-that-disappears-hands-the-parent-nothing-to-spend-again
  ;; The parent's file holds a copy of msg_S, which its subagent's file claims until that file is
  ;; gone; the parent meanwhile spends msg_N.
  (let [root (str (babashka.fs/create-temp-dir))
        dir  (babashka.fs/path root "-proj")
        main (str (babashka.fs/path dir "c.jsonl"))
        sub  (str (babashka.fs/path dir "c" "subagents" "agent-x.jsonl"))]
    (babashka.fs/create-dirs (babashka.fs/path dir "c" "subagents"))
    (is (= 108 (spent-over-passes {:claude root} :input
                                  [#(do (spit main (str (claude-line "msg_M" 100) (claude-line "msg_S" 5)))
                                        (spit sub (claude-line "msg_S" 5)))
                                   #(do (babashka.fs/delete sub)
                                        (spit main (str (claude-line "msg_M" 100) (claude-line "msg_S" 5)
                                                        (claude-line "msg_N" 3))))])))))

(defn- codex-lines [& ls] (apply str (map #(str % "\n") ls)))

(defn- codex-meta [id] (str "{\"timestamp\": \"2026-12-01T10:00:00.000Z\", \"type\": \"session_meta\", \"payload\": {\"id\": \"" id "\"}}"))

(defn- codex-count [total n]
  (str "{\"timestamp\": \"2026-12-01T10:00:01.000Z\", \"type\": \"event_msg\", \"payload\": {\"type\": \"token_count\", \"info\": {\"total_token_usage\": {\"total_tokens\": " total "}, \"last_token_usage\": {\"input_tokens\": " n ", \"output_tokens\": 0}}}}"))

(defn- codex-ctx [model]
  (str "{\"timestamp\": \"2026-12-01T10:00:02.000Z\", \"type\": \"turn_context\", \"payload\": {\"model\": \"" model "\"}}"))

(deftest a-codex-usage-is-spent-once-whatever-model-it-is-labelled-with-later
  (let [id   "0199aaaa-bbbb-cccc-dddd-eeeeffff0007"
        root (str (babashka.fs/create-temp-dir))
        _    (babashka.fs/create-dirs (babashka.fs/path root "2026"))
        a    (str (babashka.fs/path root "2026" (str "rollout-2026-12-01T10-00-00-" id ".jsonl")))
        b    (str (babashka.fs/path root "2026" (str "rollout-2026-12-01T11-00-00-" id ".jsonl")))]
    (testing "a usage read before any model is named, then named"
      (is (= 100 (spent-over-passes {:codex root} :input
                                    [#(spit a (codex-lines (codex-meta id) (codex-count 100 100)))
                                     #(spit a (codex-lines (codex-meta id) (codex-count 100 100) (codex-ctx "gpt-a")))]))))
    (testing "an earlier rollout naming its first model after a later one named another"
      (babashka.fs/delete a)
      (is (= 150 (spent-over-passes {:codex root} :input
                                    [#(do (spit a (codex-lines (codex-meta id) (codex-count 100 100)))
                                          (spit b (codex-lines (codex-meta id) (codex-ctx "gpt-b") (codex-count 150 50))))
                                     #(spit a (codex-lines (codex-meta id) (codex-count 100 100) (codex-ctx "gpt-a")))]))))))

(deftest a-message-repeated-in-the-store-is-not-counted-twice-by-the-model
  (is (= 70 (tokens-of (spend/model (input :conversations [(conv "a" [[1 70 0] [2 70 0] [3 70 0]])])) some?))
      "a counter that does not move between passes adds nothing"))

;; ── figures say what they lack ───────────────────────────────────────────────

(deftest a-figure-before-the-series-began-is-unavailable-never-zero
  (let [m (spend/model (input :since nil :conversations []))]
    (is (= {:unavailable "no :agents pass has run on this machine; the agent series have not begun"}
           (get-in m [:operator :tokens [:input "*"]]))))
  (let [m (spend/model (input :since (at 20) :conversations []))]
    (is (re-find #"after this span" (get-in m [:unattributed :tokens [:output "*"] :unavailable])))))

(deftest an-empty-figure-over-a-span-the-series-partly-covers-is-partial-never-bare
  (let [m (spend/model (input :since (at 5) :conversations []))
        f (get-in m [:operator :tokens [:input "*"]])]
    (is (= 0 (:value f)) "nothing counted")
    (is (re-find #"the agent series began at" (:partial f)) "and it says the span began before the series")))

(deftest unreadable-records-make-joined-figures-unavailable-saying-which
  (let [m (spend/model (input :conversations [(conv "a" [[1 70 0]])]
                              :unreadable [{:source "turns" :why "core unreachable"}]))]
    (is (= 70 (tokens-of m some?)) "a conversation's own tokens are the store's")
    (is (re-find #"turns \(core unreachable\)" (get-in m [:unattributed :tokens [:input "*"] :unavailable])))))

;; ── stages ───────────────────────────────────────────────────────────────────

(deftest spend-takes-the-stage-of-the-newest-ledger-entry-at-or-before-it
  (let [kinds [[0 :intent] [1 :baseline] [2 :design] [3 :design-cleared] [4 :review] [5 :qa-plan] [6 :merged]]
        ledger (mapv (fn [[n k]] {:seq (inc n) :kind k :at (+ (at n) 1)}) kinds)
        ;; one spend in each minute, after that minute's entry
        ;; under way before the series began, so its first point is the baseline
        c (conv "s" (vec (for [n (range 0 7)] [n (* 10 (inc n)) 0])) :first-message-at (at -90))
        m (spend/model (input :window {:from t0 :to (at 10) :tier :raw}
                              :conversations [c]
                              :turns [{:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t" :unit "u" :conversation "s"
                                       :status :done :runs []}]
                              :ledgers {"nido/ws-1" ledger}))
        by (:by-stage (first (:workstreams m)))]
    (is (= {:intent 10 :survey 10 :design 10 :build 10 :review 10 :qa 10}
           (update-vals (dissoc by :landing) #(get % [:input "m"]))))
    (testing "a spend before the first entry is :intent"
      (is (= 10 (get-in by [:intent [:input "m"]]))))))

(deftest a-loop-launch-s-spend-is-its-loop-s-stage
  (let [m (spend/model (input :conversations [(conv "j" [[1 10 0]])]
                              :loops [{:project "nido" :ws "ws-1" :loop "L" :kind :baseline :started-at t0
                                       :ended-at nil :status nil}]
                              :launches [{:loop "L" :launch "x" :conversation "j" :stage :judge :round 1
                                          :attempt :first :role :review-judge :started-at t0 :ended-at nil
                                          :outcome :running}]
                              :ledgers {"nido/ws-1" [{:seq 1 :kind :design-cleared :at (- t0 1)}]}))]
    (is (= {:survey {[:input "m"] 10}} (:by-stage (first (:workstreams m))))
        "a baseline loop's spend is :survey whatever the ledger says")))

(deftest a-loop-launch-s-subagent-s-spend-is-its-loop-s-stage
  (let [sub (assoc (dissoc (conv "f/s1" [[2 7 0]]) :dir)
                   :kind :subagent :unit "agent/claude/f/Explore/s1"
                   :parent "f" :agent-type "Explore" :agent-id "s1")
        in  (fn [ledger]
              (input :conversations [(conv "f" [[1 100 0]]) sub]
                     :loops [{:project "nido" :ws "ws-1" :loop "L" :kind :diff :started-at t0
                              :ended-at nil :status nil}]
                     :launches [{:loop "L" :launch "x" :conversation "f" :stage :fix :round 1
                                 :attempt :first :role :review-fixer :started-at t0 :ended-at nil
                                 :outcome :running}]
                     :ledgers ledger))]
    (is (= {:review {[:input "m"] 107}}
           (:by-stage (first (:workstreams (spend/model (in {"nido/ws-1" [{:seq 1 :kind :design-cleared :at (- t0 1)}]}))))))
        "a fixer's subagent's spend is the diff review's, as the fixer's own is, while the ledger says :build")
    (is (= {:review {[:input "m"] 107}}
           (:by-stage (first (:workstreams (spend/model (in {}))))))
        "with its ledger unread, a loop launch's subagent's stage is still its loop's")))

;; ── wall clock ───────────────────────────────────────────────────────────────

(deftest a-range-s-wait-is-clipped-to-its-workstreams-lifetimes
  ;; A blocker never answered on a workstream closed at minute 3: a range after it waits on nothing.
  (let [m (spend/model (input :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0}
                                                     {:seq 2 :kind :blocker :at (at 1)}
                                                     {:seq 3 :kind :closed :at (at 3)}]}
                              :compare {:ranges [{:from t0 :to (at 5)} {:from (at 5) :to (at 10)}]}))
        [a b] (map :wall-clock (get-in m [:compare :sides]))]
    (is (= (* 2 min) (:waiting a)) "the blocker's minutes 1 and 2, before the close")
    (is (= 0 (:waiting b)))
    (is (= (* 5 min) (:neither b)))))

(deftest the-wall-clock-split-sums-to-the-span
  (let [ledger [{:seq 1 :kind :intent :at (at 0)}
                {:seq 2 :kind :blocker :at (at 4) :answered-at (at 6)}]
        c (conv "w" [[1 10 1000] [2 20 2000] [3 20 2000] [5 30 3000] [7 30 3000]])
        m (spend/model (input :conversations [c]
                              :turns [{:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t" :unit nil :conversation "w"
                                       :status :done :runs []}]
                              :ledgers {"nido/ws-1" ledger}))
        {:keys [span working waiting neither admission]} (:wall-clock (first (:workstreams m)))]
    (is (= (* 10 min) span))
    (is (= (* 3 min) working) "the minutes its busy time rose: 1, 2 and 5")
    (is (= (* 1 min) waiting) "the blocker's minutes 4 and 5, less the working minute 5")
    (is (= (+ working waiting neither) span))
    (is (= {:unavailable "nido keeps no record of when a wait for memory ended"} admission))))

;; ── waste, trends, comparisons ───────────────────────────────────────────────

(deftest waste-names-later-rounds-relaunches-stand-ins-and-failed-turns
  (let [launch (fn [id conv round attempt] {:loop "L" :launch id :conversation conv :stage :judge :round round
                                           :attempt attempt :role :review-judge :started-at t0
                                           :ended-at (at 1) :outcome :answered})
        m (spend/model (input :conversations [(conv "a" [[1 10 0]]) (conv "b" [[1 20 0]])
                                              (conv "c" [[1 30 0]]) (conv "d" [[1 40 0]])]
                              :loops [{:project "nido" :ws "ws-1" :loop "L" :kind :diff :started-at t0
                                       :ended-at nil :status nil}]
                              :launches [(launch "x1" "a" 1 :first) (launch "x2" "b" 2 :first)
                                         (launch "x3" "c" 1 :stand-in)]
                              :turns [{:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t" :unit "u" :conversation "d"
                                       :status :failed :runs [{:launched-at t0 :last-write-at (at 2) :asked? false}]}]
                              :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0}]}))
        w (:waste (first (:workstreams m)))]
    (is (= #{[:later-round "x2" 20] [:stand-in "x3" 30] [:failed-turn "t" 40]}
           (set (map (fn [x] [(:why x) (:ref x) (get-in x [:tokens [:input "m"]])]) w))))
    (is (= (* 2 min) (:wall-ms (some #(when (= "t" (:ref %)) %) w))))))

(deftest a-failed-turn-s-wall-clock-says-which-runs-record-no-last-write
  (let [wall (fn [runs]
               (let [m (spend/model (input :conversations [(conv "d" [[1 40 0]])]
                                           :turns [{:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t" :unit "u" :conversation "d"
                                                    :status :failed :runs runs}]
                                           :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0}]}))]
                 (:wall-ms (first (:waste (first (:workstreams m)))))))]
    (is (= {:unavailable "none of its runs records both a launch and a last write"}
           (wall [{:launched-at t0 :last-write-at nil :asked? false}])))
    (is (= {:value (* 2 min) :partial "1 of its 2 runs record no launch or last write"}
           (wall [{:launched-at t0 :last-write-at (at 2) :asked? false}
                  {:launched-at (at 3) :last-write-at nil :asked? false}])))))

(deftest a-day-s-working-time-is-clipped-to-the-span-and-its-coverage-is-its-own
  (testing "the edge slots count only their part inside the window, as the workstream's split does"
    (let [m (spend/model (input :window {:from (+ t0 30000) :to (+ (at 1) 30000) :tier :raw}
                                :conversations [(conv "a" [[1 10 1000]])]
                                :turns [{:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t" :unit nil :conversation "a"
                                         :status :done :runs []}]
                                :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0}]}))]
      (is (= 30000 (get-in (first (:workstreams m)) [:wall-clock :working])))
      (is (= 30000 (:working-ms (first (:days m)))) "the same figure as the workstream's")))
  (testing "a day wholly after the series began is whole, though the window began before it"
    (let [day  86400000
          d1   (* day (inc (quot t0 day)))
          m (spend/model (input :window {:from (- d1 (* 60 min)) :to (+ d1 (* 60 min)) :tier :raw}
                                :since (- d1 (* 30 min))
                                :passes [(+ d1 min)]
                                :conversations [(conv "a" [] :points [{:at (+ d1 (* 2 min)) :tokens {[:input "m"] 10} :busy-ms 1000}]
                                                      :first-message-at (+ d1 90000))]
                                :turns [{:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t" :unit nil :conversation "a"
                                         :status :done :runs []}]
                                :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at (- d1 (* 60 min))}]}))
          day1 (first (:days m))]
      (is (= {[:input "m"] 10} (:tokens day1)))
      (is (= min (:working-ms day1))))))

(deftest daily-totals-and-comparisons-carry-the-same-figures-on-both-sides
  (let [turn (fn [ws c] {:project "nido" :stream {:kind :ws :ws ws} :turn (str "t-" ws) :unit nil :conversation c :status :done :runs []})
        m (spend/model (input :conversations [(conv "a" [[1 10 0]]) (conv "b" [[2 25 0]] :first-message-at (at 1.5))]
                              :turns [(turn "ws-1" "a") (turn "ws-2" "b")]
                              :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0}]
                                        "nido/ws-2" [{:seq 1 :kind :intent :at t0}]}
                              :compare {:workstreams ["ws-1" "ws-2"]}))]
    (is (= [{:project "nido" :day "2027-01-15" :tokens {[:input "m"] 35} :working-ms 0}] (:days m)))
    (is (= [10 25] (map #(get-in % [:tokens [:input "m"]]) (get-in m [:compare :sides]))))
    (is (apply = (map #(set (keys %)) (get-in m [:compare :sides])))))
  (let [m (spend/model (input :conversations [(conv "a" [[1 10 0] [6 30 0]])]
                              :compare {:ranges [{:from t0 :to (at 5)} {:from (at 5) :to (at 10)}]}))]
    (is (= [10 20] (map #(get-in % [:tokens [:input "m"]]) (get-in m [:compare :sides]))))))

;; ── the shapes the design declares ───────────────────────────────────────────

(defn- declared-in
  "The Kinds canvas file `path` declares, as malli registry entries under namespace `prefix`: each
   Kind's schema with every other Kind it names made a reference — one of its own by `prefix`, one
   another canvas file declares by the alias it is required under (`acct/RowFact` → :acct/RowFact)."
  [path prefix]
  (let [forms (with-open [r (java.io.PushbackReader. (clojure.java.io/reader path))]
                (doall (take-while some? (repeatedly #(read {:eof nil} r)))))
        kinds (into {} (keep (fn [f] (when (and (seq? f) (= 'Kind (first f))) [(second f) (last f)]))) forms)
        ref   (fn [x] (cond (and (symbol? x) (contains? kinds x)) (keyword prefix (name x))
                            (and (symbol? x) (#{"acct" "job"} (namespace x))) (keyword (namespace x) (name x))
                            :else x))]
    (into {} (map (fn [[k v]] [(keyword prefix (name k)) (clojure.walk/postwalk ref v)])) kinds)))

(def ^:private declared
  "The Kinds canvas/coordinator/view/spend.clj declares, and those of the AccountingRow's it reads."
  (merge (declared-in "canvas/coordinator/view/spend.clj" "spend")
         (declared-in "canvas/coordinator/record/accounting.clj" "acct")
         (declared-in "canvas/core/job.clj" "job")))

(def ^:private registry {:registry (merge (m/default-schemas) declared)})

(defn- valid? [kind x]
  (m/validate (m/schema (keyword "spend" kind) registry) x))

(deftest the-model-and-its-owners-validate-as-the-design-declares-them
  (let [in (input :conversations [(conv "a" [[1 10 1000] [2 20 2000]]) (conv "op" [[1 5 0]] :dir "/h/operator")
                                  (assoc (dissoc (conv "a/x" [[2 7 0]]) :dir) :kind :subagent :unit "agent/claude/a/Explore/x"
                                         :parent "a" :agent-type "Explore" :agent-id "x")]
                  :turns [{:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t" :unit "u" :conversation "a" :status :failed
                           :runs [{:launched-at t0 :last-write-at (at 2) :asked? true}]}]
                  :sessions [{:conversation "op" :cwd "/h/operator" :owner {:kind :none}
                              :prompts [t0] :stops [(at 1)]}]
                  :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0} {:seq 2 :kind :blocker :at (at 3) :answered-at nil}]}
                  :compare {:ranges [{:from t0 :to (at 5)} {:from (at 5) :to (at 10)}]})]
    (is (valid? "SpendInput" in) "the fixture is a SpendInput")
    (let [m (spend/model in)]
      (is (valid? "SpendModel" m) (pr-str (:errors (m/explain (m/schema :spend/SpendModel registry) m))))
      (is (every? #(valid? "SpendOwner" (:owner %)) (:conversations m))))
    (is (valid? "SpendModel" (spend/model (input :since nil :compare {:workstreams ["a" "b"]}))))))

;; ── gather ───────────────────────────────────────────────────────────────────

(deftest gather-answers-what-it-read-parsed-and-lists-what-it-could-not
  (let [root  (str (babashka.fs/create-temp-dir))
        sroot (str (babashka.fs/path root "metrology"))
        roots {:claude "test/fixtures/metrology/agents/claude" :codex "test/fixtures/metrology/agents/codex"}
        now   (System/currentTimeMillis)
        t1    (- now (* 5 min))
        t2    (- now (* 4 min))]
    (doseq [t [t1 t2]]
      (nido.metrology.store/append! sroot {:kind :agents :at t :covered #{}
                                           :points (nido.metrology.sample/agent-points roots nil t)}))
    (with-redefs [nido.metrology.store/agent-store-root (constantly sroot)
                  nido.platform.project/list-projects (constantly {:nido {}})
                  nido.coordinator.record.turns/turns (fn [& _] (throw (ex-info "core unreachable" {})))
                  nido.coordinator.record.records/loops (constantly {})
                  nido.coordinator.record.workstream/session-places (constantly [])
                  nido.coordinator.record.workstream/list-ids (constantly [])
                  nido.coordinator.record.session-events/conversation-logs (fn [& _] [])
                  nido.platform.clutch/clutches (constantly [])]
      (let [in (spend/gather root now {:from (- now (* 10 min)) :to now})]
        (is (valid? "SpendInput" in) (pr-str (:errors (m/explain (m/schema :spend/SpendInput registry) in))))
        (is (seq (:conversations in)) "every conversation of the fixture logs")
        (is (some #(= :subagent (:kind %)) (:conversations in)))
        (is (= [t1 t2] (:passes in)))
        (is (= t1 (:since in)) "the series began at the store's first :agents pass")
        (is (= [{:source "turns" :why "core unreachable"}] (:unreadable in))
            "a source that could not be read is listed, never read as empty")
        (testing "and the model of it validates"
          (is (valid? "SpendModel" (spend/model in))))))))

(deftest gather-lists-an-agent-log-the-agents-pass-could-not-read
  (let [root  (str (babashka.fs/create-temp-dir))
        sroot (str (babashka.fs/path root "metrology"))
        now   (System/currentTimeMillis)
        t1    (- now (* 5 min))]
    (nido.metrology.store/append! sroot {:kind :agents :at t1 :covered #{}
                                         :points [{:unit "agent-pass" :metric :agent/pass :t t1 :v t1}]})
    (nido.metrology.store/keep-agents-unread! sroot {:paths #{"/p/proj/c.jsonl"}})
    (with-redefs [nido.metrology.store/agent-store-root (constantly sroot)
                  nido.platform.project/list-projects (constantly {:nido {}})
                  nido.coordinator.record.turns/turns (constantly [])
                  nido.coordinator.record.records/loops (constantly {})
                  nido.coordinator.record.workstream/session-places (constantly [])
                  nido.coordinator.record.workstream/list-ids (constantly [])
                  nido.coordinator.record.session-events/conversation-logs (fn [& _] [])
                  nido.platform.clutch/clutches (constantly [])]
      (let [in (spend/gather root now {:from (- now (* 10 min)) :to now})
            m  (spend/model in)]
        (is (some #(= "store: /p/proj/c.jsonl" (:source %)) (:unreadable in)) (pr-str (:unreadable in)))
        (is (re-find #"c\.jsonl" (str (get-in m [:unattributed :tokens [:input "*"] :unavailable])))
            "a conversation whose log did not read is no spend: the figure says what it lacks")
        (is (re-find #"c\.jsonl" (str (get-in m [:operator :tokens [:input "*"] :unavailable]))))))))

(deftest gather-lists-an-agents-pass-failing-outright-for-a-window-after-it-began
  (let [root  (str (babashka.fs/create-temp-dir))
        sroot (str (babashka.fs/path root "metrology"))
        now   (System/currentTimeMillis)
        t1    (- now (* 20 min))
        failed-at (- now (* 8 min))]
    (nido.metrology.store/append! sroot {:kind :agents :at t1 :covered #{}
                                         :points [{:unit "agent-pass" :metric :agent/pass :t t1 :v t1}]})
    (nido.metrology.store/keep-agents-unread! sroot {:paths #{} :failed {:at failed-at :why "AccessDeniedException: /c"}})
    (with-redefs [nido.metrology.store/agent-store-root (constantly sroot)
                  nido.platform.project/list-projects (constantly {:nido {}})
                  nido.coordinator.record.turns/turns (constantly [])
                  nido.coordinator.record.records/loops (constantly {})
                  nido.coordinator.record.workstream/session-places (constantly [])
                  nido.coordinator.record.workstream/list-ids (constantly [])
                  nido.coordinator.record.session-events/conversation-logs (fn [& _] [])
                  nido.platform.clutch/clutches (constantly [])]
      (let [in (spend/gather root now {:from (- now (* 30 min)) :to now})]
        (is (some #(and (= "store: :agents pass" (:source %)) (re-find #"AccessDenied" (:why %))) (:unreadable in))
            (pr-str (:unreadable in)))
        (is (re-find #"AccessDenied" (str (get-in (spend/model in) [:unattributed :tokens [:input "*"] :unavailable])))
            "spend the failing passes never read is no measured zero"))
      (is (not-any? #(= "store: :agents pass" (:source %))
                    (:unreadable (spend/gather root now {:from (- now (* 30 min)) :to (- now (* 10 min))})))
          "a window that ended before the passes failed holds what they read"))))

(deftest gather-lists-a-store-row-that-does-not-parse
  (let [root  (str (babashka.fs/create-temp-dir))
        sroot (str (babashka.fs/path root "metrology"))
        now   (System/currentTimeMillis)
        t1    (- now (* 5 min))
        seg   (* 5 min (quot t1 (* 5 min)))]
    (nido.metrology.store/append! sroot {:kind :agents :at t1 :covered #{}
                                         :points [{:unit "agent/claude/c" :metric :agent/input-tokens :t t1 :v 5 :label "m"}
                                                  {:unit "agent-pass" :metric :agent/pass :t t1 :v t1}]})
    ;; a counter row cut off before its value
    (spit (str (babashka.fs/path sroot "raw" (str seg ".tsv"))) (str t1 "\tagent/claude/c\tagent/output-tokens\n") :append true)
    (with-redefs [nido.metrology.store/agent-store-root (constantly sroot)
                  nido.platform.project/list-projects (constantly {:nido {}})
                  nido.coordinator.record.turns/turns (constantly [])
                  nido.coordinator.record.records/loops (constantly {})
                  nido.coordinator.record.workstream/session-places (constantly [])
                  nido.coordinator.record.workstream/list-ids (constantly [])
                  nido.coordinator.record.session-events/conversation-logs (fn [& _] [])
                  nido.platform.clutch/clutches (constantly [])]
      (let [in (spend/gather root now {:from (- now (* 10 min)) :to now})]
        (is (some #(and (clojure.string/starts-with? (:source %) "store ")
                        (re-find #"does not parse" (:why %)))
                  (:unreadable in))
            (pr-str (:unreadable in)))
        (is (re-find #"does not parse" (str (get-in (spend/model in) [:unattributed :tokens [:input "*"] :unavailable])))
            "no token figure reads as measured")))))

(deftest gather-keeps-what-a-filter-asks-for-and-every-owner-of-the-window-s-spend
  (let [root  (str (babashka.fs/create-temp-dir))
        sroot (str (babashka.fs/path root "metrology"))
        roots {:claude "test/fixtures/metrology/agents/claude" :codex "test/fixtures/metrology/agents/codex"}
        now   (System/currentTimeMillis)
        iso   #(str (java.time.Instant/ofEpochMilli %))
        cx0   "0199aaaa-bbbb-cccc-dddd-eeeeffff0000"
        cx1   "0199aaaa-bbbb-cccc-dddd-eeeeffff0001"]
    (doseq [t [(- now (* 5 min)) (- now (* 4 min))]]
      (nido.metrology.store/append! sroot {:kind :agents :at t :covered #{}
                                           :points (nido.metrology.sample/agent-points roots nil t)}))
    (with-redefs [nido.metrology.store/agent-store-root (constantly sroot)
                  nido.platform.clutch/current (constantly [:clutch {:name "brian" :home root}])
                  nido.platform.project/list-projects (constantly {:nido {} :other {}})
                  nido.coordinator.record.turns/turns
                  (fn [& _] [{:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t1" :unit nil :status :done :conversation "conv-1" :runs []}
                             {:project "other" :stream {:kind :ws :ws "ws-1"} :turn "t2" :unit nil :status :done :conversation cx0 :runs []}])
                  nido.coordinator.record.records/loops
                  (fn [p] (if (= :other p)
                            {"L" {:loop {:kind :diff-review :started-at (iso (- now (* 60 min))) :ws "other/ws-2"}
                                  :ended-at (iso (- now (* 30 min))) :status :clean}}
                            {}))
                  nido.coordinator.record.records/loop-records
                  (fn [& _] [{:kind :agent-launch :launch "x" :conversation cx1 :stage :judge :round 1 :attempt :first
                              :role :review-judge :started-at (- now (* 59 min)) :ended-at (- now (* 31 min))
                              :outcome :answered}])
                  nido.coordinator.record.workstream/session-places (constantly [])
                  nido.coordinator.record.workstream/list-ids (constantly [])
                  nido.coordinator.record.workstream/read-ws
                  (fn [_ _] {:entries [{:seq 1 :kind :intent :at (iso (- now (* 90 min)))}]})
                  nido.coordinator.record.session-events/conversation-logs
                  (fn [] [{:id "conv-2" :cwd "/elsewhere" :unparsed 0 :untimed-cwd? false
                           :events [{:event :stop :at (iso (- now (* 3 86400000)))}]}])
                  ;; conv-2's transcript records it ran in /h/operator: the first clutch's
                  ;; operator directory, though this process acts for another.
                  nido.platform.clutch/clutches (constantly [{:name "mothership" :home "/h"} {:name "brian" :home root}])]
      (let [in (spend/gather root now {:from (- now (* 10 min)) :to now})
            m  (spend/model in)
            owner-of (fn [c] (:owner (some #(when (= (str "agent/" c) (:unit %)) %) (:conversations m))))]
        (is (valid? "SpendInput" in) (pr-str (:errors (m/explain (m/schema :spend/SpendInput registry) in))))
        (is (= [{:name "mothership" :operator-dir "/h/operator"} {:name "brian" :operator-dir (str root "/operator")}]
               (:clutches in))
            "the machine's clutches, each by its operator directory")
        (is (= "/h/operator" (:dir (some #(when (= "agent/claude/conv-2" (:unit %)) %) (:conversations in))))
            "the directory the conversation's log records, read from the store")
        (is (= {:role :operator :clutch "mothership"} (owner-of "claude/conv-2"))
            "the operator of whichever clutch's operator directory its series names, by no record of this clutch's")
        (is (= {:role :review-judge :project "other" :ws "ws-2" :loop "L" :launch "x"} (owner-of (str "codex/" cx1)))
            "a launch whose loop ended before the window still owns the spend placed in it"))
      (let [in (spend/gather root now {:from (- now (* 10 min)) :to now :project "nido" :ws "ws-1"})]
        (is (= [["nido" "ws-1"]] (map (juxt :project (comp :ws :stream)) (:turns in)))
            "a workstream is its project's: another project's ws-1 is not kept")
        (is (and (seq (:conversations in))
                 (every? #(= "conv-1" (or (:parent %) (:conversation %))) (:conversations in)))
            "only the conversations the kept records name, and their subagents")
        (is (= [] (:loops in)) "another project's loops are not read")))))

(deftest the-series-began-at-the-first-pass-s-own-time-not-its-bucket-s
  (let [sroot (str (babashka.fs/path (str (babashka.fs/create-temp-dir)) "metrology"))
        now   (System/currentTimeMillis)
        hour  3600000
        t     (+ (* hour (quot (- now (* 3 86400000)) hour)) (* 37 min) 12345)]
    (nido.metrology.store/append! sroot {:kind :agents :at t :covered #{"agent-pass"}
                                         :points (filterv #(= "agent-pass" (:unit %))
                                                          (nido.metrology.sample/agent-points {} nil t))})
    (nido.metrology.store/downsample! sroot (+ t (* 3 hour)))
    (is (= t (#'spend/first-pass sroot now))
        "a pass at :37:12 aggregated into its hour's bucket still began the series at :37:12")))

;; ── round 2: availability derived from what a figure reads ─────────────────

(deftest a-run-with-no-launch-time-makes-its-turn-s-waste-partial
  (let [m (spend/model (input :conversations [(conv "d" [[1 40 0]])]
                              :turns [{:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t" :unit "u" :conversation "d"
                                       :status :failed :runs [{:launched-at t0 :last-write-at (at 2) :asked? false}]}]
                              :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0}]}
                              :unreadable [{:source "runs: nido/ws-1/t" :why "1 of its runs record no launch time"}]))]
    (is (= {:value (* 2 min) :partial "1 of its 2 runs record no launch or last write"}
           (:wall-ms (first (:waste (first (:workstreams m)))))))))

(deftest a-run-file-that-does-not-read-makes-its-turn-s-waste-duration-unavailable
  (let [run {:launched-at t0 :last-write-at (at 2) :asked? false}
        m (spend/model (input :conversations [(conv "d" [[1 40 0]])]
                              :turns [{:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t" :unit "u" :conversation "d"
                                       :status :failed :runs [run]}
                                      {:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t2" :unit "u" :conversation "d"
                                       :status :failed :runs [run]}]
                              :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0}]}
                              :unreadable [{:source "runs: nido/ws-1/t" :why "run-2/launched does not read: denied"}]))
        by (into {} (map (juxt :ref :wall-ms)) (:waste (first (:workstreams m))))]
    (is (= {:unavailable "could not read runs: nido/ws-1/t (run-2/launched does not read: denied)"} (by "t")))
    (is (= (* 2 min) (by "t2")) "another turn's runs read whole")
    (testing "which turn spent what is told by the workstream's runs, so a turn's tokens say they could not be"
      (let [fs (concat (mapcat vals (vals (:by-turn (first (:workstreams m)))))
                       (mapcat (comp vals :tokens) (:waste (first (:workstreams m)))))]
        (is (seq fs))
        (is (every? #(and (map? %) (contains? % :unavailable)) fs))))))

(deftest waste-wall-clock-takes-the-window-s-coverage
  (let [m (spend/model (input :since (at 20)
                              :conversations [(conv "d" [[1 40 0]])]
                              :turns [{:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t" :unit "u" :conversation "d"
                                       :status :failed :runs [{:launched-at t0 :last-write-at (at 2) :asked? false}]}]
                              :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0}]}))]
    (is (contains? (:wall-ms (first (:waste (first (:workstreams m))))) :unavailable)
        "a window wholly before the series began says so of its waste durations too")))

(deftest the-operator-total-reads-only-the-operator-s-own-sources
  (let [total (fn [unreadable] (get-in (spend/model (input :conversations [(conv "op" [[1 5 0]] :dir "/h/operator")]
                                                           :unreadable unreadable))
                                       [:operator :tokens]))]
    (doseq [src ["turns" "loops" "launches: L" "sessions" "sessions: z" "ledgers: nido/ws-1" "runs: nido/ws-1/t"]]
      (is (= {[:input "m"] 5} (total [{:source src :why "x"}]))
          (str "another source that could not be read leaves it whole: " src)))
    (doseq [src ["store /s" "clutches"]]
      (let [toks (total [{:source src :why "x"}])]
        (is (and (seq toks) (every? :unavailable (vals toks)))
            (str "the operator chat's own records could not be read: " src))))))

(deftest a-range-s-wall-clock-is-unavailable-when-a-ledger-could-not-be-read
  (let [m (spend/model (input :conversations [(conv "a" [[1 10 1000]])]
                              :unreadable [{:source "ledgers: nido/ws-9" :why "core unreachable"}]
                              :compare {:ranges [{:from t0 :to (at 5)} {:from (at 5) :to (at 10)}]}))]
    (is (every? #(contains? (get-in % [:wall-clock :waiting]) :unavailable) (get-in m [:compare :sides])))))

(deftest a-session-s-wait-ends-at-its-next-prompt-in-any-of-its-conversations
  (let [owner {:kind :session :project "nido" :ws "ws-1" :session "s"}
        m (spend/model (input :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0}]}
                              :sessions [{:conversation "A" :cwd "/w" :owner owner :prompts [] :stops [(at 1)]}
                                         {:conversation "B" :cwd "/w" :owner owner :prompts [(at 3)] :stops []}]))]
    (is (= (* 2 min) (get-in (first (:workstreams m)) [:wall-clock :waiting]))
        "A's stop at minute 1 waits until B is prompted at minute 3")))

(deftest gather-reads-the-ledger-of-a-workstream-that-only-waits
  (let [root  (str (babashka.fs/create-temp-dir))
        sroot (str (babashka.fs/path root "metrology"))
        now   (System/currentTimeMillis)
        iso   #(str (java.time.Instant/ofEpochMilli %))]
    (nido.metrology.store/append! sroot {:kind :agents :at (- now (* 20 min)) :covered #{}
                                         :points (nido.metrology.sample/agent-points {} nil (- now (* 20 min)))})
    (with-redefs [nido.metrology.store/agent-store-root (constantly sroot)
                  nido.platform.clutch/current (constantly [:clutch {:name "brian" :home root}])
                  nido.platform.project/list-projects (constantly {:nido {}})
                  nido.coordinator.record.turns/turns (fn [& _] [])
                  nido.coordinator.record.records/loops (constantly {})
                  nido.coordinator.record.workstream/session-places (constantly [])
                  nido.coordinator.record.workstream/list-ids (constantly ["ws-old" "ws-closed"])
                  nido.coordinator.record.workstream/read-ws
                  (fn [_ w] {:entries (if (= w "ws-old")
                                        [{:seq 1 :kind :intent :at (iso (- now (* 3 86400000)))}
                                         {:seq 2 :kind :blocker :at (iso (- now (* 2 86400000)))}]
                                        [{:seq 1 :kind :intent :at (iso (- now (* 3 86400000)))}
                                         {:seq 2 :kind :closed :at (iso (- now (* 2 86400000)))}])})
                  nido.coordinator.record.workstream/entry-text (constantly nil)
                  nido.coordinator.record.session-events/conversation-logs
                  (fn [] [{:id "z" :cwd "/w" :events [] :unparsed 0 :untimed-cwd? false}])
                  nido.platform.clutch/clutches (constantly [])]
      (let [in (spend/gather root now {:from (- now (* 10 min)) :to now})
            m  (spend/model in)]
        (is (= ["nido/ws-old"] (keys (:ledgers in))) "an open workstream with nothing in the window; not a closed one")
        (is (= (* 10 min) (get-in (first (:workstreams m)) [:wall-clock :waiting]))
            "its unanswered blocker waits the whole window"))
      (with-redefs [nido.coordinator.record.session-events/conversation-logs
                    (fn [] [{:id "z" :cwd "/w" :events [] :unparsed 2 :untimed-cwd? false}])]
        (is (some #(= {:source "sessions: z" :why "2 of its lines do not parse"} %)
                  (:unreadable (spend/gather root now {:from (- now (* 10 min)) :to now})))
            "a session log line that does not parse is named"))
      (with-redefs [nido.coordinator.record.session-events/conversation-logs
                    (fn [] [{:id "y" :cwd nil :events [] :unparsed 3 :untimed-cwd? false}])]
        (is (some #(= {:source "sessions: y" :why "3 of its lines do not parse"} %)
                  (:unreadable (spend/gather root now {:from (- now (* 10 min)) :to now})))
            "a log whose unparsed lines left it no directory is still named unreadable"))
      (with-redefs [nido.coordinator.record.turns/turns
                    (fn [& _] [{:project "nido" :stream {:kind :ws :ws "ws-old"} :turn "t9" :unit nil :status :failed
                                :conversation "c9" :runs [{:launched-ms nil :last-write-ms nil :asked? false}]}])]
        (let [in (spend/gather root now {:from (- now (* 10 min)) :to now})]
          (is (= [] (:turns in)) "a turn none of whose runs has a launch time meets no window")
          (is (some #(= {:source "runs: nido/ws-old/t9" :why "1 of its runs record no launch time"} %)
                    (:unreadable in))
              "and its warning survives the turn's admission"))))))

;; ── round 3: a conversation's spend split by the record it ran under ────────

(deftest a-resumed-conversation-s-spend-is-split-among-its-launches
  (let [launch (fn [id round start end] {:loop "L" :launch id :conversation "f" :stage :fix :round round
                                         :attempt :first :role :review-fixer :started-at (at start)
                                         :ended-at (at end) :outcome :answered})
        m (spend/model (input :conversations [(conv "f" [[1 100 0] [4 150 0] [7 175 0]])]
                              :loops [{:project "nido" :ws "ws-1" :loop "L" :kind :diff :started-at t0
                                       :ended-at nil :status nil}]
                              :launches [(launch "x1" 1 0 1) (launch "x2" 2 3 4) (launch "x3" 3 6 7)]
                              :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0}]}
                              :compare {:workstreams ["nido/ws-1" "nido/ws-1"]}))
        w (:waste (first (:workstreams m)))]
    (is (= {"x2" 50 "x3" 25} (into {} (map (fn [x] [(:ref x) (get-in x [:tokens [:input "m"]])])) w))
        "each later round carries the counter's rise while it ran, not the conversation's whole spend")
    (is (= 75 (get-in m [:compare :sides 0 :waste-tokens [:input "m"]])) "and the side sums each once")))

(deftest a-launch-s-or-turn-s-waste-holds-what-its-subagents-spent-within-it
  (let [sub    (fn [id parent pts] (assoc (dissoc (conv (str parent "/" id) pts) :dir)
                                          :kind :subagent :unit (str "agent/claude/" parent "/Explore/" id)
                                          :parent parent :agent-type "Explore" :agent-id id))
        launch (fn [id round start end] {:loop "L" :launch id :conversation "f" :stage :fix :round round
                                         :attempt :first :role :review-fixer :started-at (at start)
                                         :ended-at (at end) :outcome :answered})
        m (spend/model (input :conversations [(conv "f" [[1 100 0] [4 150 0]])
                                              (sub "s1" "f" [[1 7 0]])   ; spent within x1, a first round
                                              (sub "s2" "f" [[4 9 0]])   ; spent within x2, a later round
                                              (conv "d" [[6 40 0]])
                                              (sub "s3" "d" [[6 5 0]])]  ; spent within the failed turn
                              :loops [{:project "nido" :ws "ws-1" :loop "L" :kind :diff :started-at t0
                                       :ended-at nil :status nil}]
                              :launches [(launch "x1" 1 0 1) (launch "x2" 2 3 4)]
                              :turns [{:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t" :unit "u" :conversation "d"
                                       :status :failed :runs [{:launched-at (at 5) :last-write-at (at 7) :asked? false}]}]
                              :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0}]}))
        row (first (:workstreams m))]
    (is (= {"x2" 59 "t" 45}
           (into {} (map (fn [x] [(:ref x) (get-in x [:tokens [:input "m"]])])) (:waste row)))
        "a later round's waste holds its subagent's spend, and a first round's subagent is no waste")
    (is (= 21 (get-in row [:by-role :specialist [:input "m"]])) "the subagents stay specialists")))

(deftest a-conductor-conversation-s-spend-is-split-among-its-turns
  (let [turn (fn [id start] {:project "nido" :stream {:kind :ws :ws "ws-1"} :turn id :unit nil :conversation "c" :status :done
                             :runs [{:launched-at (at start) :last-write-at (at (inc start)) :asked? false}]})
        m (spend/model (input :conversations [(conv "c" [[1 10 0] [5 30 0]])]
                              :turns [(turn "t1" 0) (turn "t2" 3)]
                              :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0}]}))]
    (is (= {"t1" {[:input "m"] 10} "t2" {[:input "m"] 20}} (:by-turn (first (:workstreams m)))))))

(deftest gather-admits-a-failed-turn-only-when-its-runs-meet-the-window
  (let [root  (str (babashka.fs/create-temp-dir))
        sroot (str (babashka.fs/path root "metrology"))
        now   (System/currentTimeMillis)
        turn  (fn [id launched] {:project "nido" :stream {:kind :ws :ws "ws-1"} :turn id :unit "u" :status :failed :conversation nil
                                 :runs [{:launched-ms launched :last-write-ms (+ launched min) :asked? false}]})]
    (nido.metrology.store/append! sroot {:kind :agents :at (- now (* 30 min)) :covered #{}
                                         :points (nido.metrology.sample/agent-points {} nil (- now (* 30 min)))})
    (with-redefs [nido.metrology.store/agent-store-root (constantly sroot)
                  nido.platform.clutch/current (constantly [:clutch {:name "brian" :home root}])
                  nido.platform.project/list-projects (constantly {:nido {}})
                  nido.coordinator.record.turns/turns (fn [& _] [(turn "inside" (- now (* 15 min)))
                                                                 (turn "after" (- now (* 2 min)))])
                  nido.coordinator.record.records/loops (constantly {})
                  nido.coordinator.record.workstream/session-places (constantly [])
                  nido.coordinator.record.workstream/list-ids (constantly [])
                  nido.coordinator.record.workstream/read-ws
                  (fn [_ _] {:entries [{:seq 1 :kind :intent :at (str (java.time.Instant/ofEpochMilli (- now (* 60 min))))}]})
                  nido.coordinator.record.session-events/conversation-logs (fn [] [])
                  nido.platform.clutch/clutches (constantly [])]
      (is (= ["inside"] (map :turn (:turns (spend/gather root now {:from (- now (* 20 min)) :to (- now (* 10 min))}))))
          "a turn that ran wholly after the window is not of it"))))

;; ── round 4: the hourly tier, lifetimes, the operator's own sources ─────────

(defn- value [f] (if (map? f) (:value f) f))

(defn- hourly-model
  "The model of the hour `h0` read from the 1h tier the store aggregates `passes` — [[pass-time
   input-tokens] …] of conversation `id`, first message at `first-msg` — into, with the pass
   marker's own points, and `more` merged into its input."
  [h0 id passes first-msg & {:as more}]
  (let [unit (str "agent/claude/" id)
        pts  (for [[t n] passes
                   pt [{:t t :unit unit :metric :agent/input-tokens :label "m" :v n}
                       {:t t :unit unit :metric :agent/busy-ms :v 1000}
                       {:t t :unit unit :metric :agent/first-message-ms :v first-msg}
                       {:t t :unit "agent-pass" :metric :agent/pass :v t}]]
               pt)
        bs   (#'nido.metrology.store/aggregate pts 3600000)
        span {:tier :1h :before {}
              :series (update-vals (group-by (juxt :unit :metric :label) bs)
                                   (fn [xs] (mapv #(dissoc % :unit :metric :label) xs)))}]
    (spend/model (merge (input :window {:from h0 :to (+ h0 3600000) :tier :1h}
                               :since (- h0 (* 600 min)) :passes (mapv first passes)
                               :conversations (#'spend/agent-series span h0 (+ h0 3600000)))
                        more))))

(deftest an-hour-s-spend-is-placed-at-its-last-pass-not-at-the-hour
  (let [h0 (* 3600000 (inc (quot t0 3600000)))
        m  (hourly-model h0 "h" [[(+ h0 (* 10 min)) 100] [(+ h0 (* 55 min)) 200]] (+ h0 min)
                         :turns [{:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t" :unit "u" :conversation "h" :status :done
                                  :runs [{:launched-at h0 :last-write-at (+ h0 (* 56 min)) :asked? false}]}]
                         :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at (- h0 (* 60 min))}
                                                {:seq 2 :kind :baseline :at (+ h0 (* 30 min))}]})
        by (:by-stage (first (:workstreams m)))]
    (is (= {:survey 200} (update-vals by #(value (get % [:input "m"]))))
        "the bucket's spend, its :10 reading's included, is placed at its last pass, :55, after the baseline at :30")
    (is (re-find #"approximate to the hour" (str (get-in by [:survey [:input "m"] :partial])))
        "the stage changed inside the hour, so which stage that spend was in is approximate")))

(deftest an-hour-two-launches-shared-is-dealt-out-and-marked-approximate
  (let [h0 (* 3600000 (inc (quot t0 3600000)))
        launch (fn [id round s e] {:loop "L" :launch id :conversation "f" :stage :fix :round round
                                   :attempt :first :role :review-fixer :started-at (+ h0 (* s min))
                                   :ended-at (+ h0 (* e min)) :outcome :answered})
        m  (hourly-model h0 "f" [[(+ h0 (* 10 min)) 100] [(+ h0 (* 55 min)) 300]] (+ h0 min)
                         :loops [{:project "nido" :ws "ws-1" :loop "L" :kind :diff :started-at h0
                                  :ended-at nil :status nil}]
                         :launches [(launch "x1" 1 5 20) (launch "x2" 2 25 50)]
                         :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at (- h0 (* 60 min))}]})
        row (first (:workstreams m))
        x2  (some #(when (= "x2" (:ref %)) %) (:waste row))]
    (is (= 150 (value (get-in x2 [:tokens [:input "m"]])))
        "its share of the bucket's spend, placed at :55 and dealt out between the two launches that ran in the hour — not the bucket's whole spend")
    (is (re-find #"approximate to the hour" (str (get-in x2 [:tokens [:input "m"] :partial]))))
    (is (= 300 (get-in row [:tokens [:input "m"]])) "the workstream holds every share: whole, and not approximate")))

(deftest a-reopened-workstream-is-measured-to-its-first-end
  (let [m (spend/model (input :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0}
                                                     {:seq 2 :kind :closed :at (at 3)}
                                                     {:seq 3 :kind :intent :at (at 5)}
                                                     {:seq 4 :kind :closed :at (at 8)}]}))]
    (is (= (* 3 min) (get-in (first (:workstreams m)) [:wall-clock :span])))))

(deftest a-day-s-working-time-is-clipped-to-its-workstreams-lifetimes
  (let [turn {:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t" :unit nil :conversation "a" :status :done :runs []}
        day  (fn [ledger pts]
               (let [m (spend/model (input :conversations [(conv "a" [] :points pts :first-message-at t0)]
                                           :turns [turn] :ledgers {"nido/ws-1" ledger}))]
                 [(get-in (first (:workstreams m)) [:wall-clock :working]) (:working-ms (first (:days m)))]))]
    (testing "a workstream begun inside a slot counts only its part of it, as its row does"
      (is (= [30000 30000] (day [{:seq 1 :kind :intent :at (+ t0 30000)}]
                                [{:at (+ t0 45000) :tokens {[:input "m"] 10} :busy-ms 1000}]))))
    (testing "activity after it closed is no working time of its day"
      (is (= [min min] (day [{:seq 1 :kind :intent :at t0} {:seq 2 :kind :closed :at (at 2)}]
                            [{:at (+ t0 30000) :tokens {[:input "m"] 10} :busy-ms 1000}
                             {:at (at 5) :tokens {[:input "m"] 20} :busy-ms 2000}]))))))

(deftest a-waste-duration-reads-no-session-log
  (let [m (spend/model (input :conversations [(conv "d" [[1 40 0]])]
                              :turns [{:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t" :unit "u" :conversation "d"
                                       :status :failed :runs [{:launched-at t0 :last-write-at (at 2) :asked? false}]}]
                              :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0}]}
                              :unreadable [{:source "sessions: z" :why "2 of its lines do not parse"}]))
        row (first (:workstreams m))]
    (is (= (* 2 min) (:wall-ms (first (:waste row)))) "a session log that does not read leaves a turn's duration whole")
    (is (contains? (get-in row [:tokens [:input "*"]]) :unavailable)
        "while whose tokens are whose — a person's session among the owners — cannot be told")))

;; ── round 5: a window that begins or ends inside an hour bucket ─────────────

(defn- gather-hourly
  "What gather reads of conversation c — first message at h+5m, its input read as 100 at h+10m
   and 300 at h+55m, the store's first pass at h−2h, every pass 20 days ago so the window is read
   from the 1h tier — over [from, to) given as minutes from h."
  [from-m to-m]
  (let [root  (str (babashka.fs/create-temp-dir))
        sroot (str (babashka.fs/path root "metrology"))
        now   (System/currentTimeMillis)
        hour  3600000
        h     (* hour (quot (- now (* 20 86400000)) hour))
        pass  (fn [t pts] {:kind :agents :at t :covered #{}
                           :points (conj pts {:unit "agent-pass" :metric :agent/pass :t t :v t})})
        conv  (fn [t n] [{:unit "agent/claude/c" :metric :agent/input-tokens :label "m" :t t :v n}
                         {:unit "agent/claude/c" :metric :agent/busy-ms :t t :v 0}
                         {:unit "agent/claude/c" :metric :agent/first-message-ms :t t :v (+ h (* 5 min))}])]
    (nido.metrology.store/append! sroot (pass (- h (* 2 hour)) []))
    (nido.metrology.store/append! sroot (pass (+ h (* 10 min)) (conv (+ h (* 10 min)) 100)))
    (nido.metrology.store/append! sroot (pass (+ h (* 55 min)) (conv (+ h (* 55 min)) 300)))
    ;; each call closes the tier buckets one step further
    (dotimes [_ 4] (nido.metrology.store/downsample! sroot (+ h (* 3 hour))))
    (with-redefs [nido.metrology.store/agent-store-root (constantly sroot)
                  nido.platform.project/list-projects (constantly {:nido {}})
                  nido.coordinator.record.turns/turns (constantly [])
                  nido.coordinator.record.records/loops (constantly {})
                  nido.coordinator.record.workstream/session-places (constantly [])
                  nido.coordinator.record.workstream/list-ids (constantly [])
                  nido.coordinator.record.session-events/conversation-logs (fn [& _] [])
                  nido.platform.clutch/clutches (constantly [])]
      (let [in (spend/gather root now {:from (+ h (* from-m min)) :to (+ h (* to-m min))})]
        {:tier (get-in in [:window :tier])
         :passes (mapv #(quot (- % h) min) (:passes in))
         :spent (get-in (spend/model in) [:conversations 0 :tokens [:input "m"]])}))))

(deftest a-window-inside-an-hour-bucket-takes-the-readings-whose-passes-fall-in-it
  (testing "a window beginning at :30 holds the bucket's last pass, :55, and so the bucket's whole spend"
    (is (= {:tier :1h :passes [10 55] :spent 300} (gather-hourly 30 90))))
  (testing "a window ending at :30 holds the :10 reading and none of the spend, placed at :55"
    (is (= {:tier :1h :passes [-120 10] :spent nil} (gather-hourly -30 30)))))

(deftest gather-lists-a-clutch-registry-that-does-not-read
  (let [root (str (babashka.fs/create-temp-dir))
        now  (System/currentTimeMillis)]
    (with-redefs [nido.platform.clutch/clutches (fn [] (throw (ex-info "clutches.edn does not parse" {})))
                  nido.platform.project/list-projects (constantly {:nido {}})
                  nido.coordinator.record.turns/turns (constantly [])
                  nido.coordinator.record.records/loops (constantly {})
                  nido.coordinator.record.workstream/session-places (constantly [])
                  nido.coordinator.record.workstream/list-ids (constantly [])
                  nido.coordinator.record.session-events/conversation-logs (fn [& _] [])]
      (let [in (spend/gather root now {:from (- now (* 10 min)) :to now})]
        (is (some #(= {:source "store" :why "clutches.edn does not parse"} %) (:unreadable in))
            "which store holds the series could not be told: listed, not thrown")
        (is (valid? "SpendInput" in))
        (is (contains? (get-in (spend/model in) [:operator :tokens [:input "*"]]) :unavailable))))))

(deftest gather-lists-a-store-span-that-does-not-parse-into-series
  (let [root (str (babashka.fs/create-temp-dir))
        now  (System/currentTimeMillis)]
    (with-redefs [nido.metrology.store/agent-store-root (constantly "/s")
                  nido.metrology.store/read-span
                  (constantly {:tier :1h :before {}
                               :series {["agent-pass" :agent/pass nil] [{:t (- now 3600000) :count 1}]}})
                  nido.platform.clutch/clutches (constantly [])
                  nido.platform.project/list-projects (constantly {:nido {}})
                  nido.coordinator.record.turns/turns (constantly [])
                  nido.coordinator.record.records/loops (constantly {})
                  nido.coordinator.record.workstream/session-places (constantly [])
                  nido.coordinator.record.workstream/list-ids (constantly [])
                  nido.coordinator.record.session-events/conversation-logs (fn [& _] [])]
      (let [in (spend/gather root now {:from (- now (* 10 min)) :to now})]
        (is (some #(= "store /s" (:source %)) (:unreadable in)) "a pass bucket with no pass time is listed, not thrown")
        (is (valid? "SpendInput" in))))))

;; ── the person's decisions at entry 128 ──────────────────────────────────────

(deftest a-waste-duration-is-cut-to-the-window-as-its-tokens-are
  (let [launch (fn [id round s e] {:loop "L" :launch id :conversation "b" :stage :judge :round round
                                   :attempt :first :role :review-judge :started-at s :ended-at e
                                   :outcome :answered})
        m (spend/model (input :conversations [(conv "b" [[1 20 0]]) (conv "d" [[1 40 0]])]
                              :loops [{:project "nido" :ws "ws-1" :loop "L" :kind :diff :started-at (at -30)
                                       :ended-at nil :status nil}]
                              :launches [(launch "x1" 1 (at -30) (at -20)) (launch "x2" 2 (at -5) (at 3))]
                              :turns [{:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t" :unit "u" :conversation "d"
                                       :status :failed
                                       :runs [{:launched-at (at -10) :last-write-at (at 2) :asked? false}
                                              {:launched-at (at 8) :last-write-at (at 15) :asked? false}]}]
                              :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at (at -60)}]}))
        by (into {} (map (juxt :ref :wall-ms)) (:waste (first (:workstreams m))))]
    (is (= (* 3 min) (by "x2")) "a launch begun before the window counts from its start")
    (is (= (* 4 min) (by "t")) "a turn's runs count their parts inside [0, 10): 2 and 2 minutes")))

(defn- gather-with-a-lagging-hour
  "What gather reads of conversation c over [from, to), as minutes from an hour h twenty days ago —
   read from the 1h tier — with passes at h+10 and h+55 and, when `late?`, one at h+70 that the
   1-minute tier holds and the hour tier has not aggregated yet."
  [from-m to-m late?]
  (let [root  (str (babashka.fs/create-temp-dir))
        sroot (str (babashka.fs/path root "metrology"))
        now   (System/currentTimeMillis)
        hour  3600000
        h     (* hour (quot (- now (* 20 86400000)) hour))
        pass  (fn [t pts] {:kind :agents :at t :covered #{}
                           :points (conj pts {:unit "agent-pass" :metric :agent/pass :t t :v t})})
        conv  (fn [t n] [{:unit "agent/claude/c" :metric :agent/input-tokens :label "m" :t t :v n}
                         {:unit "agent/claude/c" :metric :agent/busy-ms :t t :v 0}
                         {:unit "agent/claude/c" :metric :agent/first-message-ms :t t :v (+ h (* 5 min))}])]
    (nido.metrology.store/append! sroot (pass (- h (* 2 hour)) []))
    (nido.metrology.store/append! sroot (pass (+ h (* 10 min)) (conv (+ h (* 10 min)) 100)))
    (nido.metrology.store/append! sroot (pass (+ h (* 55 min)) (conv (+ h (* 55 min)) 300)))
    (when late? (nido.metrology.store/append! sroot (pass (+ h (* 70 min)) (conv (+ h (* 70 min)) 350))))
    ;; closes every minute to h+73 and the hours ending by then: the hour from h+60 stays open
    (dotimes [_ 4] (nido.metrology.store/downsample! sroot (+ h (* 75 min))))
    (with-redefs [nido.metrology.store/agent-store-root (constantly sroot)
                  nido.platform.project/list-projects (constantly {:nido {}})
                  nido.coordinator.record.turns/turns (constantly [])
                  nido.coordinator.record.records/loops (constantly {})
                  nido.coordinator.record.workstream/session-places (constantly [])
                  nido.coordinator.record.workstream/list-ids (constantly [])
                  nido.coordinator.record.session-events/conversation-logs (fn [& _] [])
                  nido.platform.clutch/clutches (constantly [])]
      (let [in (spend/gather root now {:from (+ h (* from-m min)) :to (+ h (* to-m min))})]
        {:held-to (some-> (get-in in [:window :held-to]) (- h) (quot min))
         :spent (get-in (spend/model in) [:conversations 0 :tokens [:input "m"]])}))))

(deftest a-bucketed-window-says-it-lacks-the-passes-its-tier-has-not-aggregated
  (testing "a pass the hour tier lacks makes a window reaching past its last bucket partial"
    (let [{:keys [held-to spent]} (gather-with-a-lagging-hour 30 90 true)]
      (is (= 60 held-to))
      (is (= 300 (:value spent)))
      (is (re-find #"the 1h tier holds no pass after .* spend placed after it is in no figure" (str (:partial spent))))))
  (testing "a stretch no pass ran in is held whole"
    (is (= {:held-to nil :spent 300} (gather-with-a-lagging-hour 30 90 false))))
  (testing "a window ending inside what the tier holds is whole"
    (is (= {:held-to nil :spent 300} (gather-with-a-lagging-hour 30 60 true)))))

(deftest a-figure-wholly-past-what-its-tier-holds-is-unavailable
  (let [m (spend/model (input :window {:from t0 :to (at 10) :tier :1m :held-to t0}
                              :conversations [(conv "a" [[1 10 0]])]))]
    (is (re-find #"the 1m tier holds no pass after"
                 (str (get-in m [:conversations 0 :tokens [:input "*"] :unavailable]))))))

(deftest gather-warns-of-untimed-runs-of-a-workstream-a-failed-turn-admitted
  ;; ws-x's ledger is listed by no project, so only its failed turn that ran in the window brings
  ;; it into the model; its other turn's untimed runs still make its wall clock say so.
  (let [root  (str (babashka.fs/create-temp-dir))
        sroot (str (babashka.fs/path root "metrology"))
        now   (System/currentTimeMillis)]
    (nido.metrology.store/append! sroot {:kind :agents :at (- now (* 20 min)) :covered #{}
                                         :points (nido.metrology.sample/agent-points {} nil (- now (* 20 min)))})
    (with-redefs [nido.metrology.store/agent-store-root (constantly sroot)
                  nido.platform.project/list-projects (constantly {:nido {}})
                  nido.coordinator.record.turns/turns
                  (fn [& _] [{:project "nido" :stream {:kind :ws :ws "ws-x"} :turn "t1" :unit nil :status :failed :conversation "c1"
                              :runs [{:launched-ms (- now (* 8 min)) :last-write-ms (- now (* 2 min)) :asked? false}]}
                             {:project "nido" :stream {:kind :ws :ws "ws-x"} :turn "t2" :unit nil :status :done :conversation "c2"
                              :runs [{:launched-ms nil :last-write-ms nil :asked? false}]}])
                  nido.coordinator.record.records/loops (constantly {})
                  nido.coordinator.record.workstream/session-places (constantly [])
                  nido.coordinator.record.workstream/list-ids (constantly [])
                  nido.coordinator.record.workstream/read-ws (constantly nil)
                  nido.coordinator.record.session-events/conversation-logs (fn [] [])
                  nido.platform.clutch/clutches (constantly [])]
      (let [in (spend/gather root now {:from (- now (* 10 min)) :to now})]
        (is (= ["t1"] (map :turn (:turns in))))
        (is (some #(= {:source "runs: nido/ws-x/t2" :why "1 of its runs record no launch time"} %)
                  (:unreadable in)))))))

;; ── a trigger's run: its project's spend, no workstream's (the person's answer, entry 131) ──

(def ^:private run-turn
  {:project "nido" :stream {:kind :run :run "review-analysis-1" :trigger "review-analysis"} :turn "first"
   :unit "review-analysis-1" :conversation "r" :status :failed
   :runs [{:launched-at t0 :last-write-at (at 4) :asked? false}]})

(deftest a-run-s-conversation-is-the-run-s-and-its-subagents-too
  (let [facts {:turns {"r" run-turn} :launches {} :loops {} :sessions {} :clutches []}
        o     (spend/owner-of (conv "r" []) facts)]
    (is (= {:role :run :project "nido" :run "review-analysis-1" :trigger "review-analysis" :turn "first"} o))
    (is (= o (spend/owner-of (conv "s" [] :kind :subagent :parent "r" :agent-type "Explore" :agent-id "x")
                             (assoc facts :parents {"r" o})))
        "a subagent of a run's conversation is the run's as it stands")))

(deftest a-run-s-spend-is-its-project-s-in-a-row-of-its-own
  (let [m (spend/model (input :conversations [(conv "r" [[1 30 0]]) (conv "w" [[1 5 0]])]
                              :turns [run-turn
                                      {:project "nido" :stream {:kind :ws :ws "ws-1"} :turn "t" :unit nil :conversation "w"
                                       :status :done :runs [{:launched-at t0 :last-write-at (at 2) :asked? false}]}]
                              :ledgers {"nido/ws-1" [{:seq 1 :kind :intent :at t0}]}))]
    (is (= [{:project "nido" :run "review-analysis-1" :trigger "review-analysis" :tokens {[:input "m"] 30}}]
           (:runs m)))
    (is (= {[:input "m"] 35} (:tokens (first (:days m)))) "the project's day holds its run's spend and its workstream's")
    (is (= ["ws-1"] (map :ws (:workstreams m))) "a run is no workstream")
    (is (= {[:input "m"] 5} (:tokens (first (:workstreams m)))))
    (is (empty? (:waste (first (:workstreams m)))) "a failed run's turn is no workstream's waste")
    (is (= {} (:tokens (:unattributed m))) "nor unattributed")))

(deftest gather-keeps-a-run-s-turn-naming-its-run
  (let [root  (str (babashka.fs/create-temp-dir))
        sroot (str (babashka.fs/path root "metrology"))
        now   (System/currentTimeMillis)]
    (nido.metrology.store/append! sroot {:kind :agents :at (- now (* 20 min)) :covered #{}
                                         :points (nido.metrology.sample/agent-points {} nil (- now (* 20 min)))})
    (with-redefs [nido.metrology.store/agent-store-root (constantly sroot)
                  nido.platform.project/list-projects (constantly {:nido {}})
                  nido.coordinator.record.turns/turns
                  (fn [& _] [{:project "nido" :stream {:kind :run :run "run-1" :trigger "sweep"} :turn "first"
                              :unit "run-1" :status :failed :conversation "c1"
                              :runs [{:launched-ms (- now (* 8 min)) :last-write-ms (- now (* 2 min)) :asked? false}
                                     {:launched-ms nil :last-write-ms nil :asked? false}]
                              :unreadable [{:file "run-2/outcome" :why "denied"}]}])
                  nido.coordinator.record.records/loops (constantly {})
                  nido.coordinator.record.workstream/session-places (constantly [])
                  nido.coordinator.record.workstream/list-ids (constantly [])
                  nido.coordinator.record.session-events/conversation-logs (fn [] [])
                  nido.platform.clutch/clutches (constantly [])]
      (let [in (spend/gather root now {:from (- now (* 10 min)) :to now})]
        (is (= [{:kind :run :run "run-1" :trigger "sweep"}] (map :stream (:turns in))))
        (is (= {} (:ledgers in)) "a run has no ledger to read")
        (is (not-any? #(re-find #"^runs: " (:source %)) (:unreadable in))
            "a run's turn holds no wait, so its run files are told of no workstream")
        (is (valid? "SpendInput" in) "a run's turn is a TurnFact")
        (let [m (spend/model in)]
          (is (valid? "SpendModel" m) "and its row a SpendModel's")
          (is (every? #(valid? "SpendOwner" (:owner %)) (:conversations m))))))))

;; ── what the Jobs' AccountingRows sum to [accounting-is-the-read] ───────────

(defn- row-fact [ws type stage outcome queue running]
  {:ws ws :ended-at (at 5)
   :row (cond-> {:job (str "j-" queue "-" running) :type type :owners [{:kind :workstream :id ws}]
                 :outcome outcome :requests [] :queue-ms queue :starved-ms 0 :held-ms 0
                 :running-ms running :attempts 1 :tokens {} :usage {}}
          stage (assoc :stage stage))})

(deftest the-jobs-rows-are-summed-per-workstream-stage-type-and-owner
  (let [rows [(row-fact "nido/ws-1" :implement :implement :succeeded 10 1000)
              (row-fact "nido/ws-1" :diff-review :review-implementation :failed 30 3000)
              (row-fact "nido/ws-2" :implement :implement :succeeded 20 2000)]
        sm   (spend/model (input :rows rows))
        jobs (:jobs sm)]
    (is (valid? "SpendModel" sm) (pr-str (:errors (m/explain (m/schema :spend/SpendModel registry) sm))))
    (is (= {"nido/ws-1" 2 "nido/ws-2" 1} (update-vals (:by-workstream jobs) :jobs)))
    (is (= {:implement 3000 :diff-review 3000} (update-vals (:by-type jobs) :running-ms)))
    (is (= #{:implement :review-implementation} (set (keys (:by-stage jobs)))))
    (is (= {:type :implement :ended 2 :not-succeeded 0 :queue-p50 10 :queue-p95 20
            :running-p50 1000 :running-p95 2000}
           (dissoc (first (filter #(= :implement (:type %)) (get-in jobs [:flow :types]))) :per-day))
        "the dated flow snapshot: per JobType, at the median and the 95th percentile")
    (is (= (at 10) (get-in jobs [:flow :to])) "dated by the window's end"))
  (is (not (contains? (spend/model (input)) :jobs)) "no rows read, no figures claimed"))
