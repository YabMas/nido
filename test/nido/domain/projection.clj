(ns nido.domain.projection
  "The adapter verdict holds the core to its declared domain through (`nido.domain.model`): a
   workstream's state (`nido.core.domain`, unqualified and keyed for the fold) read as a WORLD of
   the vocabulary's entities, and each declared action enacted as the core command its `:enacts`
   names.

   It lives beside the tests, not in the Domain band: the band declares and depends on no part of
   nido, and reading the core's state is the core's business. Every place the two do not line up
   by naming alone is marked `;; ≠`.

   The adapter's state is the core's workstream state and the world's clock, `{:core state :now
   ms}`. Time passing changes nothing the core holds; a command an action enacts with `:now true`
   is stamped with the world's now, as the core's writer stamps its clock."
  (:require [nido.core.domain :as d]))

(def ws-id
  "The workstream's id. ≠ A workstream's state does not hold its own id: the stream is keyed
   outside it, so the world names the one workstream it projects."
  "ws")

(defn- keyed [k xs] (into {} (map (juxt k identity)) xs))
(defn- nns [m] (into {} (remove (comp nil? val)) m))
(def ^:private active #{:running :asked :resolved})

(defn- option-names
  "≠ the core's option says its consequence, and one that says none is refused; the world names the
   branch alone, so `core-value` gives each a consequence and this reads the branch back."
  [options]
  (mapv :option options))

(defn- call-value
  "A job's call as the Call value. ≠ the core names the call's own key `:id`; a value shape has no
   id, so the vocabulary names it `:call/key`."
  [c]
  (when (map? c)
    {:call/key (:id c) :call/question (:question c) :call/explored (:explored c) :call/options (option-names (:options c))}))

(defn- inbox-item
  "An inbox item `i` under `id`, as heard (by conductor turn `by`) or not."
  [id i by]
  (nns {:inbox-item/id id :inbox-item/kind (:kind i)
        ;; ≠ a fired watch names the unit its condition was on; the item is about the watch
        :inbox-item/unit (when-not (= :watch-fired (:kind i)) (:unit i))
        :inbox-item/job (:job i) :inbox-item/ask (:ask i) :inbox-item/want (:want i)
        :inbox-item/status (if by :heard :unheard) :inbox-item/heard-by by}))

(defn world
  "The core's workstream state, and the clock, as a world."
  [{state :core now :now}]
  (let [jobs (remove :owner (vals (:jobs state)))          ; ≠ a client Job is its opener's, not the workstream's
        units (vals (:units state))
        conductor-turns (filter #(and (nil? (:unit %)) (active (:status %))) jobs)
        order (:landing-order state)]
    {:world {"world" {:world/id "world" :world/now now}}
     :project (keyed :project/id (for [p (distinct (map :project units))] {:project/id p}))
     :workstream {ws-id (nns {:workstream/id ws-id
                         :workstream/recorded? (some? (:identity state))
                         :workstream/discarded? (boolean (:discarded? state))
                         :workstream/closed? (boolean (:closed? state))
                         :workstream/lands-by (get-in state [:binding :landing])
                         :workstream/units-opened (count units)
                         :workstream/unpaid-landings (not-empty (set (map :commit (:unpaid-landings state))))
                         :workstream/failed-upgrades (not-empty (set (map :commit (filter :failed? (:unpaid-landings state)))))})}
     :unit-of-work
     (keyed :unit-of-work/id
            (for [u units]
              (nns {:unit-of-work/id (:id u) :unit-of-work/workstream ws-id :unit-of-work/project (:project u)
                    :unit-of-work/goal (:goal u) :unit-of-work/opened (:opened u) :unit-of-work/status (:status u)
                    :unit-of-work/held? (boolean (:held? u)) :unit-of-work/landing? (boolean (:landing? u))
                    ;; ≠ a unit embeds its session, which the world names as the unit
                    :unit-of-work/session (:id u)
                    ;; ≠ the core holds one landing order of (before, after) pairs
                    :unit-of-work/lands-after (not-empty (set (for [[b a] order :when (= a (:id u))] b)))
                    :unit-of-work/unknowns (not-empty (set (:unknowns u)))})))
     :session
     (keyed :session/id
            (for [u units :let [s (:session u)]]
              (nns {:session/id (:id u) :session/unit-of-work (:id u) :session/status (:status s) :session/cwd (:cwd s)
                    :session/want (d/session-want state u)})))
     :job
     (keyed :job/id
            (for [t jobs :let [[res reply] (first (:resolution t))]]
              (nns {:job/id (:id t) :job/unit-of-work (:unit t) :job/status (:status t) :job/attempt (:attempt t)
                    :job/exited (:exited t)
                    ;; ≠ the core names a landing step's job by its JobType
                    :job/landing ({:landing-prepare :prepare :landing :land} (get-in t [:spec :job-type])) :job/cwd (get-in t [:spec :cwd]) :job/call (call-value (:call t))
                    :job/resolution ({:answered :answered :returned :returned :refused :refused} res)
                    :job/reply (when res (if (keyword? reply) reply (str reply)))})))
     :operator-ask
     (keyed :operator-ask/id
            (for [a (vals (:operator-asks state)) :let [c (:content a)]]
              (nns (merge {:operator-ask/id (:id a) :operator-ask/status (:status a) :operator-ask/kind (:kind a)
                           :operator-ask/concerns (:concerns a)}
                          ;; ≠ a question nido raises itself binds nothing, and its words are the core's own
                          (when-not (:kind a)
                            {:operator-ask/binds (set (:binds a))
                             :operator-ask/question (:question c) :operator-ask/explored (:explored c)
                             :operator-ask/options (set (option-names (:options c)))})))))
     ;; ≠ the core keys a grant by its kind
     :grant (keyed :grant/id (for [[k _] (:grants state)] {:grant/id (name k) :grant/kind k}))
     ;; ≠ the queue holds one change per workstream, on its state
     :landing
     (if-let [q (:queued-landing state)]
       {"landing" {:landing/id "landing" :landing/unit-of-work (:unit q) :landing/step (:step q)
                   :landing/interruptions (:interrupted q) :landing/push-unanswered? (some? (:pushing q))
                   ;; ≠ the core keeps which commit it was, past the change that pushed it
                   :landing/push-taken? (and (some? (:pushing q)) (= (:pushing q) (:joined-push state)))}}
       {})
     :watch
     (keyed :watch/id
            (for [{:keys [id on by set-at lapses-at]} (vals (:watches state))]
              (nns {:watch/id id :watch/kind (:kind on) :watch/unit-of-work (:unit on) :watch/status (:status on)
                    :watch/at (:at on) :watch/by by :watch/set-at set-at :watch/lapses-at lapses-at})))
     ;; ≠ the claim is held on the workstream's state; the world names it as the workstream
     :review-claim
     (if-let [{l :loop :keys [kind lease-until]} (:review-claim state)]
       {ws-id {:review-claim/id ws-id :review-claim/workstream ws-id :review-claim/loop l
               :review-claim/kind kind :review-claim/lease-until lease-until}}
       {})
     ;; ≠ an item a running conductor turn hears has left the inbox for the turn's `:hears`
     :inbox-item
     (merge
      (into {} (for [[id i] (:inbox state)] [id (inbox-item id i nil)]))
      (into {} (for [t conductor-turns, [id i] (:hears t) :when (not (contains? (:inbox state) id))]
                 [id (inbox-item id i (:id t))])))}))

;; ── an action as the core's command ────────────────────────────────────────

(defn core-value
  "An input value as the core spells it: map keys lose their namespace (a call's `:call/key` is
   the core's `:id`), and an option becomes one that says its consequence (`option-names`)."
  [v]
  (cond (map? v) (into {} (map (fn [[k x]]
                                 (if (#{:call/options :ask/options} k)
                                   [:options (mapv #(hash-map :option % :consequence "It is taken.") x)]
                                   [(if (= :call/key k) :id (keyword (name k))) (core-value x)]))) v)
        (sequential? v) (mapv core-value v)
        :else v))

(defn command
  "Action `a`'s `input` as the core command its `:enacts` names: {:command kw :keys {input-key
   core-key-or-path} :const {..} :now bool :stamp :hears-the-inbox|:the-held-lease}."
  [a input {state :core now :now}]
  (let [{:keys [command keys const stamp] now? :now} (:enacts a)
        c (reduce (fn [c [ik ck]]
                    (if (contains? input ik) (assoc-in c (if (sequential? ck) ck [ck]) (core-value (get input ik))) c))
                  (merge {:command command} const) keys)
        c (cond-> c now? (assoc :now now))]
    (case stamp
      ;; ≠ a conductor turn hears the whole inbox: the set only the core's state holds
      :hears-the-inbox (assoc c :hears (vec (clojure.core/keys (:inbox state))))
      ;; ≠ control names the lease it holds, and the writer stamps it
      :the-held-lease (let [{l :loop u :lease-until} (:review-claim state)]
                        (assoc c :lease (when l {:loop l :until u}) :until u))
      c)))

(defn- step [state cmd]
  (if-let [by (:clock cmd)]
    {:state (update state :now + by) :admitted? true :events []}
    (let [[s es refused] (d/step (:core state) cmd)]
      {:state (assoc state :core s) :admitted? (nil? refused) :refusal refused :events es})))

(def adapter
  {:init (fn [] {:core d/empty-state :now 0})
   :step step
   :project world
   :enact (fn [a input state]
            (if (= :time/passes (:name a))
              {:clock (:by input)}
              (command a input state)))
   :consistent? (fn [state events] (= (:core state) (d/fold events)))
   :violations (fn [state] (set (map :violation (d/violations (:core state)))))})
