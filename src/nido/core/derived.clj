(ns nido.core.derived
  "The relations nido keeps of its workstreams, as declarations: what each is grouped and keyed by, what
   it reads, and the function that makes its rows, by name. A reading's functions live above the core,
   which names them here and requires them nowhere.

   HIDES how each reading is cut into relations, so that what a fact cannot move is not computed again.

   By family: `state`, the parts of a workstream's state; `ledger`, its ledger's index and what that
   alone says; `standing`, how its designs stand; `drain`, where drains and slices stand; `rebases`,
   the mains and what is owed onto them; `recovery`, the sessions whose failed start is held; `queue`,
   the order of the landing queue; `board`, a workstream's status, its board row and what winds down;
   `gates`, what needs the person of each project. A path in any row is as
   it is under this home."
  (:require [nido.core.aspects :as aspects]
            [nido.core.landing :as landing]
            [nido.core.mains :as mains]))

(def ^:private entries-bound
  "The most entries of one ledger a reading is handed. Exceeding a bound fails the step, so each is far
   above what any workstream holds."
  8192)

(def ^:private slices-bound "The most slices, plans or moves of one drain a reading is handed." 4096)

(defn- reading
  "The symbol of function `f` of the relations of `family`."
  [family f]
  (symbol (str "nido.coordinator.reading.relation." (name family)) (name f)))

(defn- live "The read that says a stream is a workstream." [] {:rel :ws-live :bounded 1})
(defn- entries "A read of the entries of one workstream in relation `rel`." [rel] {:rel rel :bounded entries-bound})

(def ^{:malli/schema :map} state
  "What the readings read of a workstream's state, each part a relation, so a fact that moves one part
   reaches the readings of that part alone."
  {;; cut from the stream fold's own row, whose paths are as the log keeps them: no relation here holds
   ;; that row. Grouped by its part, so a fact that moves the head alone cuts no view again
   :ws-aspect   {:group [:ws :part] :key [:ws :part :aspect] :fn `aspects/aspects
                 :reads {:view {:rel :ws-state :bounded 1}}}
   :ws-live     {:select {:from :ws-aspect :where `aspects/live-aspect?}}
   :ws-record   {:select {:from :ws-aspect :where `aspects/record-aspect?}}
   :ws-sessions {:select {:from :ws-aspect :where `aspects/sessions-aspect?}}
   :ws-units    {:select {:from :ws-aspect :where `aspects/units-aspect?}}
   :ws-core     {:select {:from :ws-aspect :where `aspects/core-aspect?}}
   ;; the core's own close, which a discarded stream keeps too
   :core-closed {:select {:from :ws-state :where `aspects/closed-head?}}
   ;; a session of a project is up while a Session of the project holds it as an up member
   :sessions-up  {:select {:from :ws-state :where `aspects/up?}}
   :session-up   {:group [:ws] :key [:ws :name] :fn `aspects/members-up :reads {:session {:rel :sessions-up :bounded 1}}}
   :live-session {:group [:project :name] :key [:project :name] :fn `aspects/live-session
                  :reads {:up {:rel :session-up :bounded 64}}}})

(def ^{:malli/schema :map} ledger
  "The ledger's index, and what one workstream's own facts say of it."
  (let [f #(reading :workstream %)]
    {:ledger-index    {:group [:ws] :key [:ws :seq] :reads {:e {:rel :ledger-entry}}
                       :fold {:init {} :add (f :index-add) :touches (f :index-touches) :extract (f :index-extract)}}
     :closure-entries {:select {:from :ledger-index :where (f :closure-entry?)}}
     :ws-closure      {:group [:ws] :key [:ws] :fn (f :closure)
                       :reads {:live (live) :entries (entries :closure-entries)}}
     :binding         {:group [:ws] :key [:ws] :reads {:b {:rel :recipe-bound}}
                       :fold {:init nil :add (f :binding-add) :extract (f :binding-extract) :order (f :fact-order)}}
     ;; the progress of the review its claim names, which the loop's own stream records
     :loop-progress   {:group [:ws] :key [:ws] :reads {:r {:rel :record}}
                       :fold {:init nil :add (f :progress-add) :extract (f :progress-extract)}}
     :claim-loop      {:group [:ws] :key [:ws] :fn (f :claim-loop) :reads {:core {:rel :ws-core :bounded 1}}}
     :claim-progress  {:join {:left :claim-loop :right :loop-progress :on [[:loop :ws]] :bounded {:left 64}}
                       :key [:ws :loop]}}))

(def ^:private design-key
  "What a design's standing is kept by: the design and the chains its footing names, so a chain's row
   reaches the designs on that chain alone, and a design whose chain is renamed leaves one group for
   another."
  [:ws :design-seq :premise-chain :goal-chain :base-goal-chain])

(def ^:private premises-key "A design and the survey it is written over." [:ws :about :premise])

(def ^{:malli/schema :map} standing
  "How each design of a workstream stands."
  (let [f #(reading :standing %)
        chain (fn [rel on] {:rel rel :by [:ws :chain] :on [:ws on] :broadcast true :bounded 1})]
    {:standing-entries {:select {:from :ledger-index :where (f :standing-entry?)}}
     ;; what each cites: every relation below reads these, and parses only what a standing weighs whole
     :standing-marks   {:group [:ws :seq] :key [:ws :seq] :fn (f :mark)
                        :reads {:e {:rel :standing-entries :bounded 1}}}
     :footing-marks    {:select {:from :standing-marks :where 'nido.coordinator.reading.standing/places?}}
     :baseline-marks   {:select {:from :standing-marks :where (f :baseline?)}}
     :intent-marks     {:select {:from :standing-marks :where (f :intent?)}}
     :baseline-chains  {:group [:ws] :key [:ws :chain] :fn (f :chains) :reads {:marks (entries :baseline-marks)}}
     :goal-chains      {:group [:ws] :key [:ws :chain] :fn (f :chains) :reads {:marks (entries :intent-marks)}}
     :design-footing   {:group [:ws] :key design-key :fn (f :footings)
                        :reads {:live (live) :marks (entries :footing-marks)}}
     :premised-designs {:select {:from :standing-marks :where (f :premised?)}}
     :premises-cold    {:group premises-key :key premises-key :fn (f :never)
                        :reads {:design {:rel :premised-designs :bounded 1}}}
     :design-premises  {:group premises-key :key premises-key :fn (f :premises) :tier :premises-cold
                        :reads {:design {:rel :premised-designs :bounded 1}
                                :survey {:rel :baseline-marks :by [:ws :seq] :on [:ws :premise]
                                         :broadcast true :bounded 1}}}
     :standing-cold    {:group design-key :key design-key :fn (f :never)
                        :reads {:footing {:rel :design-footing :bounded 1}}}
     :standing         {:group design-key :key design-key :fn (f :standing) :tier :standing-cold
                        :reads {:footing   {:rel :design-footing :bounded 1}
                                :about     {:rel :standing-marks :by [:ws :about] :on [:ws :design-seq]
                                            :broadcast true :bounded entries-bound}
                                :premises  {:rel :design-premises :by [:ws :about] :on [:ws :design-seq]
                                            :broadcast true :bounded 1}
                                :premise   (chain :baseline-chains :premise-chain)
                                :goal      (chain :goal-chains :goal-chain)
                                :base-goal (chain :goal-chains :base-goal-chain)}}}))

(def ^{:malli/schema :map} drain
  "Where drains and their slices stand, with what a drain says kept by the slice it is about."
  (let [f         #(reading :drain %)
        of-kind   (fn [pred] {:select {:from :drain-entries :where (f pred)}})
        said      (fn [k from fn-name] {:group [:ws] :key k :fn (f fn-name) :reads {:live (live) :e (entries from)}})
        of-roster (fn [op right] {op {:left :roster :right right :on [[:roster-slice :ws]] :bounded {:left 64}}
                                  :key [:ws :seq :roster-slice]})
        of-slice  (fn [right] {:join {:left :slice-in-play :right right :on [[:drain :ws] [:ws :slice]]
                                      :bounded {:left 1 :right 256}}
                               :key [:ws :seq :drain]})]
    {:drain-entries         {:select {:from :ledger-index :where (f :drain-entry?)}}
     :slice-births          (of-kind :birth?)
     :clearances            (of-kind :clearance?)
     :slice-returns         (of-kind :return?)
     :landing-requests      (of-kind :request?)
     :mode-entries          (of-kind :mode?)
     :slice-starts          (of-kind :start?)
     :slice-plans           (of-kind :plan?)
     :batch-moves           (of-kind :move?)
     :landing-entries       {:select {:from :ledger-index :where (f :landing-entry?)}}

     :slice-of              {:group [:ws] :key [:ws] :fn (f :slice-of)
                             :reads {:live (live) :births (entries :slice-births)}}
     :cleared               {:group [:ws] :key [:ws :seq] :fn (f :cleared)
                             :reads {:live (live) :e (entries :clearances) :returns (entries :slice-returns)}}
     :landing-request       (said [:ws :seq] :landing-requests :requests)
     :roster                (said [:ws :seq] :slice-starts :roster)
     :slice-plan            (said [:ws :planned] :slice-plans :plans)
     :batch-move            (said [:ws :seq] :batch-moves :moves)
     :drain-mode            (said [:ws] :mode-entries :mode)

     :landed                {:group [:ws] :key [:ws] :fn (f :landed)
                             :reads {:live (live) :entries (entries :landing-entries)}}
     :roster-landed         (of-roster :join :landed)
     :slice-shut            {:group [:ws] :key [:ws] :fn (f :shut)
                             :reads {:closure {:rel :ws-closure :bounded 1} :closed {:rel :core-closed :bounded 1}}}
     ;; a slice no row shuts is open, one the core never heard of included
     :open-slice            (of-roster :anti-join :slice-shut)

     ;; a slice its own ledger closed follows its drain no more, so what joins the two leaves it out
     :slice-closed          {:group [:ws] :key [:ws] :fn (f :closed) :reads {:closure {:rel :ws-closure :bounded 1}}}
     :slice-in-play         {:anti-join {:left :slice-of :right :slice-closed :on [[:ws :ws]]}}
     :slice-drain-mode      {:join {:left :slice-in-play :right :drain-mode :on [[:drain :ws]]
                                    :bounded {:left slices-bound}}
                             :key [:ws :drain]}
     :slice-rests           {:join {:left :slice-in-play :right :slice-plan :on [[:drain :ws] [:plan :planned]]
                                    :bounded {:left slices-bound}}
                             :key [:ws :drain :plan]}
     :slice-moves           {:join {:left :slice-in-play :right :batch-move :on [[:drain :ws]]
                                    :bounded {:left slices-bound :right slices-bound}}
                             :key [:ws :seq :drain]}
     :slice-siblings-landed {:join {:left :slice-in-play :right :roster-landed :on [[:drain :ws]]
                                    :bounded {:left slices-bound :right slices-bound}}
                             :key [:ws :seq :drain]}
     ;; what its own drain said of it, and no other's word
     :slice-clearance       (of-slice :cleared)
     :slice-request         (of-slice :landing-request)

     :slice-position        {:group [:ws] :key [:ws] :fn (f :slice-position)
                             :reads {:live     (live)
                                     :ix       (entries :ledger-index)
                                     :units    {:rel :ws-units :bounded 1}
                                     :of       {:rel :slice-of :bounded 1}
                                     :mode     {:rel :slice-drain-mode :bounded 1}
                                     :cleared  {:rel :slice-clearance :bounded 256}
                                     :requests {:rel :slice-request :bounded 256}
                                     :rests    {:rel :slice-rests :bounded 1}
                                     :moves    {:rel :slice-moves :bounded slices-bound}
                                     :siblings {:rel :slice-siblings-landed :bounded slices-bound}}}
     :drain-position        {:group [:ws] :key [:ws] :fn (f :drain-position)
                             :reads {:live (live) :ix (entries :ledger-index)}}}))

(def ^{:malli/schema :map} rebases
  "Each project's newest main, and the rebases its open units owe onto it."
  (let [units {:rel :open-unit :by [:ws :project] :bounded 256}]
    {:project-main {:group [:project] :key [:project]
                    :reads {:m {:rel :main-noted :by [:project] :on [:project]}}
                    :fold {:init nil :add `mains/main-add :extract `mains/main-extract :order `mains/main-order}}
     :open-unit    {:group [:ws] :key [:ws :unit] :fn `mains/open-units :reads {:core {:rel :ws-core :bounded 1}}}
     :units-cold   {:group [:ws :project] :key [:ws :project] :fn `mains/cold :reads {:units units}}
     :rebases-owed {:group [:ws :project] :key [:ws :project :unit] :fn `mains/owed :tier :units-cold
                    :reads {:units units
                            :main {:rel :project-main :by [:project] :on [:project] :broadcast true :bounded 1}}}}))

(def ^:private failures-bound "The most failures of one session, or recoveries of one failure, a reading is handed." 4096)

(def ^{:malli/schema :map} recovery
  "The sessions whose failed start is held on a nido defect, each found from the failures the clutch kept."
  (let [f       #(reading :recovery %)
        rec     (fn [from fn-name k] {:group [:ws :seq] :key k :fn (f fn-name) :reads {:record {:rel from :bounded 1}}})
        records (fn [pred] {:select {:from :record :where (f pred)}})
        of-said (fn [fn-name k] {:group [:ws] :key k :fn (f fn-name) :reads {:said {:rel :recovery-said :bounded 1}}})
        by      (fn [attrs rel] {:rel rel :by attrs :bounded failures-bound})]
    {:running-source     {:group [:ws] :key [:ws] :reads {:r {:rel :running-release}}
                          :fold {:init nil :add (f :release-add) :extract (f :release-extract)
                                 :order (reading :workstream :fact-order)}}
     :run-opened         {:select {:from :stream-opened :where (f :run-opening?)}}
     :run-records        (records :run-record?)
     :recovery-said      {:group [:ws] :key [:ws] :fn (f :said)
                          :reads {:opened {:rel :run-opened :bounded 1} :records (entries :run-records)}}
     :recovery-named     (of-said :named [:ws :failure])
     :recovery-settled   (of-said :settled [:ws :failure])
     :recovery-phoned    (of-said :phoned [:ws :failure :source])

     :start-records      (records :start-record?)
     :dismissal-records  (records :dismissal-record?)
     :kept-records       (records :kept-record?)
     :start-failure      (rec :start-records :start-failure [:ws :seq])
     :recovery-dismissal (rec :dismissal-records :dismissal [:ws :seq])
     :kept-settled       (rec :kept-records :kept-settled [:ws :seq :failure])
     :kept-held          (rec :kept-records :kept-held [:ws :seq :failure :source])

     ;; a person's dismissal settles every failure named on the run
     :recovery-dismissed {:group [:run] :key [:run] :fn (f :dismissed) :reads {:dismissals (by [:run] :recovery-dismissal)}}
     :dismissed-failure  {:join {:left :recovery-named :right :recovery-dismissed :on [[:run :run]]
                                 :bounded {:left failures-bound}}
                          :key [:ws :run :failure]}
     :failure-settled    {:group [:failure] :key [:failure] :fn (f :failure-settled)
                          :reads {:run (by [:failure] :recovery-settled) :dismissed (by [:failure] :dismissed-failure)
                                  :kept (by [:failure] :kept-settled)}}
     :failure-phoned     {:group [:failure :source] :key [:failure :source] :fn (f :failure-phoned)
                          :reads {:run (by [:failure :source] :recovery-phoned) :kept (by [:failure :source] :kept-held)}}
     :failure-held       {:join {:left :failure-phoned :right :running-source :on [[:source :source]]
                                 :bounded {:left failures-bound :right 1}}
                          :key [:failure :source]}
     :start-owed         {:anti-join {:left :start-failure :right :failure-settled :on [[:failure :failure]]
                                      :bounded {:left 64}}
                          :key [:ws :seq :failure]}
     :start-held         {:join {:left :start-owed :right :failure-held :on [[:failure :failure]]
                                 :bounded {:left 64 :right 1}}
                          :key [:ws :seq :failure]}
     :held-start         {:group [:project :session] :key [:project :session] :fn (f :held-start)
                          :reads {:held (by [:project :session] :start-held)}}
     :failed-start       {:group [:ws] :key [:ws] :fn (f :failed-start) :reads {:core {:rel :ws-core :bounded 1}}}
     :ws-held-start      {:join {:left :failed-start :right :held-start :on [[:project :project] [:session :session]]
                                 :bounded {:left 64}}
                          :key [:ws :project :session]}}))

(def ^{:malli/schema :map} queue
  "The one queue of the changes a clutch lands, whichever project each is of."
  {:queued-change {:group [:ws] :key [:ws] :fn `landing/queued :reads {:core {:rel :ws-core :bounded 1}}}
   :landing-order {:group [:queue] :key [:queue :ws] :fn `landing/positions
                   :reads {:changes {:rel :queued-change :by [:queue] :on [:queue] :bounded 4096}}}})

(def ^{:malli/schema :map} board
  "A workstream's status, and its board row."
  (let [f    #(reading :board %)
        one  (fn [rel] {:rel rel :bounded 1})
        both {:ix (entries :ledger-index) :standing (entries :standing) :sessions (one :ws-sessions)}]
    {:pipeline  {:group [:ws] :key [:ws] :fn (f :status)
                 :reads (merge both {:live (live) :binding {:rel :binding} :slice-pos (one :slice-position)
                                     :drain-pos (one :drain-position)})}
     :board-row {:group [:ws] :key [:ws] :fn (f :row)
                 :reads (merge both {:rec (one :ws-record) :core (one :ws-core) :pipeline (one :pipeline)
                                     :progress (one :claim-progress)
                                     :open-slices {:rel :open-slice :bounded slices-bound}
                                     :held (one :ws-held-start) :place {:rel :landing-order :by [:ws] :bounded 1}})}
     ;; a finished workstream with a session up is winding down; found from the session, so one coming
     ;; up or going down reaches the workstreams it worked on and no other
     :finished-worker {:group [:ws] :key [:ws :project :worker] :fn (f :workers) :reads {:row (one :board-row)}}
     :live-worker     {:join {:left :finished-worker :right :live-session :on [[:project :project] [:worker :name]]
                              :bounded {:left 64}}
                       :key [:ws :project :worker]}
     :winding-down    {:group [:ws] :key [:ws] :fn (f :winding-down)
                       :reads {:row (one :board-row) :live {:rel :live-worker :bounded 64}}}
     :board           {:select {:from :board-row :where (f :shown?)}}}))

(def ^{:malli/schema :map} gates
  "What needs the person of each project, and how much of each kind: a workstream's move reaches the cards
   of its own project alone."
  (let [f  #(reading :gate %)
        of [:project :trigger]]
    {:triggers          {:group [:project] :key [:project] :reads {:t {:rel :triggers-loaded :by [:project] :on [:project]}}
                         :fold {:init nil :add (f :triggers-add) :extract (f :triggers-extract)
                                :order (reading :workstream :fact-order)}}
     :scheduled-trigger {:group [:project] :key of :fn (f :scheduled) :reads {:triggers {:rel :triggers}}}
     :finished-runs     {:select {:from :ws-state :where `aspects/run?}}
     :trigger-run       {:group [:ws] :key [:ws] :fn (f :trigger-run) :reads {:run {:rel :finished-runs :bounded 1}}}
     :trigger-standing  {:group of :key of :reads {:r {:rel :trigger-run :by of :on of}}
                         :fold {:init nil :needs-rows true :order (f :fired-order)
                                :add (f :standing-of) :retract (f :standing-of) :extract (f :standing-extract)}}
     :red-schedule      {:group of :key of :fn (f :red)
                         :reads {:scheduled {:rel :scheduled-trigger :bounded 1} :standing {:rel :trigger-standing}}}
     :ws-gate           {:group [:ws] :key [:ws] :fn (f :of-workstream) :reads {:row {:rel :board-row :bounded 1}}}
     :project-gate      {:group [:project] :key [:project :about] :fn (f :of-project)
                         :reads {:ws {:rel :ws-gate :by [:project] :bounded 4096}
                                 :red {:rel :red-schedule :by [:project] :bounded 4096}}}
     :gate-tally        {:group-by {:from :project-gate :by [:project :kind] :agg {:n :count}}}}))

(def ^{:malli/schema :map} relations
  "Every relation of every family."
  (merge state ledger standing drain rebases recovery queue board gates))

(def ^{:malli/schema [:vector :keyword]} entry-readers
  "The relations whose functions read what an entry or a record says, which a parse is kept for. A read
   by any other is counted as undeclared."
  [:ws-closure :loop-progress :standing-marks :design-premises :standing :slice-of :cleared :landing-request
   :landed :roster :slice-plan :batch-move :drain-mode :slice-position :drain-position :pipeline :board-row
   :recovery-said :start-failure :recovery-dismissal :kept-settled :kept-held])
