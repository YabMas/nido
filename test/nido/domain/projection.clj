(ns nido.domain.projection
  "The boundary between the core and its declared domain, both ways: a workstream's state
   (`nido.core.domain`, unqualified and keyed for the fold) read as a WORLD of the vocabulary's
   entities, and an operation's input enacted as the core command it is.

   It lives beside the tests, not in the Domain band: the band declares and depends on no part of
   nido, and reading the core's state is the core's business. Every place the two do not line up
   by naming alone is marked `;; ≠`."
  (:require [clojure.string :as str]
            [nido.core.domain :as d]))

(def ws-id
  "The workstream's id. ≠ A workstream's state does not hold its own id: the stream is keyed
   outside it, so the world names the one workstream it projects."
  "ws")

(defn- ask-content
  "A core ask's content as an AskContent value. ≠ the core names the call `:id`."
  [c]
  (when (map? c)
    {:ask-content/call (:id c)
     :ask-content/question (:question c)
     :ask-content/explored (:explored c)
     :ask-content/options (mapv (fn [o] {:ask-option/option (:option o)
                                         :ask-option/consequence (:consequence o)})
                                (:options c))}))

(def ^:private inbox-kinds
  #{:job-ended :job-asked :unit-merged :unit-released :unit-ready :unknown :session-failed
    :watch-fired :chat :notice :hand-over :arrival :ask-answered :landing-granted :main-moved
    :woken :blocker-answered :conductor-woken})

(defn- keyed [id-key vs] (into {} (map (juxt id-key identity)) vs))

(defn world
  "The core's workstream `state` as a world: entity name -> id -> value."
  [state]
  (let [jobs (remove :owner (vals (:jobs state)))           ; ≠ a client Job is its opener's, not the workstream's
        projects (into (set (map :project (vals (:units state)))) (keys (:mains state)))]
    {:workstream
     {ws-id (cond-> {:workstream/id ws-id
                     :workstream/created? (some? (:identity state))
                     :workstream/discarded? (boolean (:discarded? state))
                     :workstream/closed? (boolean (:closed? state))
                     :workstream/conductor-stopped? (boolean (:conductor-stopped? state))}
              (:review-claim state)
              (assoc :workstream/review-claim
                     (let [{l :loop :keys [kind lease-until]} (:review-claim state)]
                       {:review-claim/loop l :review-claim/kind kind :review-claim/lease-until lease-until})))}

     :project
     (keyed :project/id
            (for [p projects :let [m (get-in state [:mains p])]]
              {:project/id p :project/main (:commit m) :project/main-observed-at (:observed-at m)}))

     :unit-of-work
     (keyed :unit-of-work/id
            (for [u (vals (:units state))]
              {:unit-of-work/id (:id u)
               :unit-of-work/workstream ws-id                                         ; ≠ implicit
               :unit-of-work/project (:project u)
               :unit-of-work/goal (:goal u)
               :unit-of-work/status (:status u)
               :unit-of-work/held? (boolean (:held? u))
               :unit-of-work/landing? (boolean (:landing? u))
               :unit-of-work/session (:id u)                                  ; ≠ named by its UnitOfWork
               :unit-of-work/session-want (d/session-want state u)                    ; ≠ derived by a fn
               :unit-of-work/unknowns (mapv (fn [k] {:unknown/key k}) (sort (:unknowns u)))
               :unit-of-work/base (:base u)
               :unit-of-work/rebase-failed (:rebase-failed u)}))

     ;; ≠ a UnitOfWork's state holds its session's status, with no id of its own
     :session
     (keyed :session/id
            (for [u (vals (:units state)) :let [s (:session u)]]
              (cond-> {:session/id (:id u) :session/unit-of-work (:id u)
                       :session/project (:project u)
                       :session/status (:status s)}
                (:cwd s) (assoc :session/cwd (:cwd s))
                (:gave-up s) (assoc :session/gave-up (:gave-up s)))))

     :job
     (keyed :job/id
            (for [t jobs]
              (cond-> {:job/id (:id t) :job/workstream ws-id
                       :job/unit-of-work (:unit t) :job/status (:status t)
                       :job/latest-attempt (:attempt t)
                       :job/exited (:exited t)
                       :job/cwd (get-in t [:spec :cwd])                       ; ≠ nested in :spec
                       :job/machine (get-in t [:machine :state])}
                (:call t) (assoc :job/call (ask-content (:call t))))))

     ;; ≠ the core holds a Job's Attempts as a vector on its machine
     :attempt
     (keyed :attempt/id
            (for [t jobs, a (get-in t [:machine :attempts])]
              (cond-> {:attempt/id (str (:id t) "|" (:n a)) :attempt/job (:id t)
                       :attempt/n (:n a) :attempt/started-at (:started-at a)}
                (:enclosure a) (assoc :attempt/enclosure (:enclosure a))
                (:ended-at a) (assoc :attempt/ended-at (:ended-at a))
                (:ended a) (assoc :attempt/ended (:ended a)))))

     :operator-ask
     (keyed :operator-ask/id
            (for [a (vals (:operator-asks state))]
              {:operator-ask/id (:id a) :operator-ask/workstream ws-id
               :operator-ask/kind (:kind a)
               :operator-ask/status (:status a)
               :operator-ask/concerns (:concerns a)
               :operator-ask/content (ask-content (:content a))}))

     ;; ≠ the core holds an ask's calls as a set on the ask
     :binding
     (keyed :binding/id
            (for [a (vals (:operator-asks state)), j (:binds a)]
              {:binding/id (str (:id a) "|" j) :binding/ask (:id a) :binding/job j}))

     :grant
     (keyed :grant/id
            (for [[kind _] (:grants state)]
              {:grant/id (name kind) :grant/workstream ws-id :grant/kind kind}))

     :watch
     (keyed :watch/id
            (for [w (vals (:watches state)) :let [on (:on w)]]
              {:watch/id (:id w) :watch/workstream ws-id
               :watch/kind (:kind on)
               :watch/unit-of-work (when (= :session (:kind on)) (:unit on))
               :watch/status (:status on)
               :watch/elsewhere? (some? (:ws on))
               :watch/by (:by w)
               :watch/set-at (:set-at w)
               :watch/lapses-at (:lapses-at w)}))

     ;; ≠ the core holds the landing order as a set of pairs
     :precedence
     (keyed :precedence/id
            (for [[b a] (:landing-order state)]
              {:precedence/id (str b ">" a) :precedence/workstream ws-id
               :precedence/before b :precedence/after a}))

     :chat-message
     (keyed :chat-message/id
            (for [m (:chat state)]
              {:chat-message/id (:id m) :chat-message/workstream ws-id
               :chat-message/from (:from m) :chat-message/job (:job m)}))

     :notice
     (keyed :notice/id
            (for [n (:notices state)] {:notice/id n :notice/workstream ws-id}))

     :inbox-item
     (keyed :inbox-item/id
            (for [[id i] (:inbox state)]
              {:inbox-item/id id :inbox-item/workstream ws-id
               :inbox-item/kind (if (inbox-kinds (:kind i)) (:kind i) :other)
               :inbox-item/project (when (= :main-moved (:kind i)) (:project i))}))

     ;; ≠ a conductor job holds the items it heard as a map on the job
     :hearing
     (keyed :hearing/id
            (for [t jobs, item (keys (:hears t))]
              {:hearing/id (str (:id t) "|" item) :hearing/job (:id t) :hearing/item item}))}))

;; ── an operation as the core's command ─────────────────────────────────────

(defn- core-value
  "An input value as the core spells it: an AskContent's call becomes its `:id`, and every other
   key loses its namespace."
  [v]
  (cond
    (map? v) (into {} (map (fn [[k x]]
                             [(if (= k :ask-content/call) :id (keyword (name k))) (core-value x)]))
                   v)
    (sequential? v) (mapv core-value v)
    :else v))

(defn command
  "Operation `op`'s `input` as the core command it is enacted as, against core `state`, read off
   its `:operation/enacts`: {:command kw :keys {input-key core-key-or-path} :const {..}
   :when {boolean-input-key {..}} :vector #{core-key} :pair [k k] :binds [k k] :stamp kw}."
  [op input state]
  (let [{:keys [command keys const vector pair binds stamp] whens :when} (:operation/enacts op)
        c (reduce (fn [c [ik ck]]
                    (if (contains? input ik)
                      (assoc-in c (if (sequential? ck) ck [ck]) (core-value (get input ik)))
                      c))
                  (merge {:command command} const) keys)
        c (reduce (fn [c [ik m]] (if (true? (get input ik)) (merge c m) c)) c whens)
        c (reduce (fn [c k] (update c k #(if (some? %) [%] []))) c vector)
        c (cond-> c
            pair  (assoc :pairs [(mapv input pair)])
            binds (assoc :binds (vec (distinct (map input binds)))))]
    (case stamp
      ;; ≠ "hear the whole inbox" names a set only the core's state holds
      :hears-the-inbox (assoc c :hears (vec (clojure.core/keys (:inbox state))))
      ;; ≠ the writer stamps the lease control holds when the lapse is decided
      :the-held-lease (let [{l :loop u :lease-until} (:review-claim state)
                            lease (when l {:loop l :until u})]
                        (cond-> (assoc c :lease lease)
                          (nil? (:until c)) (assoc :until u)))
      c)))

(defn malformed?
  "Whether a call's question breaks the ask form, as the core reads it."
  [q]
  (or (str/blank? q) (str/includes? q "\n") (not (str/ends-with? q "?"))))
