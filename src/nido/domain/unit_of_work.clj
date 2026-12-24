(ns nido.domain.unit-of-work
  "A unit of work: one goal in one project, with a session of its own its jobs run in. It is opened
   by the conductor, may be held still by the person, lands in the order the conductor sets, and
   ends merged or retracted. What a job of it did that nobody observed is recorded as unknown, and
   nothing runs in it again until the conductor settles each.")

(def UnitOfWork
  [:map
   [:unit-of-work/id :string]
   [:unit-of-work/workstream {:lexicon/ref :workstream :lexicon/parent true} :string]
   [:unit-of-work/project {:lexicon/ref :project :doc "the project it changes"} :string]
   [:unit-of-work/goal {:doc "what it is to achieve"} :string]
   [:unit-of-work/status {:doc "open, then merged or retracted"
                          :lexicon/lifecycle {:doc "open until it merges or is retracted"
                                              :initial #{:open} :edges {:open #{:merged :retracted}}
                                              :terminal #{:merged :retracted}}}
    [:enum :open :merged :retracted]]
   [:unit-of-work/opened {:doc "its place among the workstream's units, by opening"} :int]
   [:unit-of-work/held? {:doc "the person holds it still: no job of it runs"
                         :lexicon/lifecycle {:doc "held and let go by the person"
                                             :initial #{false} :edges {false #{true} true #{false}}}}
    [:enum false true]]
   [:unit-of-work/landing? {:doc "it is landing: on its way to main"
                            :lexicon/lifecycle {:doc "landing from when it begins until it merges"
                                                :initial #{false} :edges {false #{true} true #{false}}}}
    [:enum false true]]
   [:unit-of-work/session {:lexicon/ref :session :lexicon/card [1 1]
                           :doc "the session its jobs run in, named as the unit"} :string]
   [:unit-of-work/lands-after {:lexicon/ref :unit-of-work :optional true
                               :doc "the units it may land only after"} [:set :string]]
   [:unit-of-work/unknowns {:optional true
                            :doc "what a job of it may have done that nobody observed, each settled by the conductor"}
    [:set :string]]])

(def behaviour
  '{:lexicon/behaviour :unit-of-work
    :lexicon/doc "One goal in one project, holding a session and owning its jobs."
    :lexicon/queries
    [{:name unit-of-work/busy :doc "one of its jobs is active" :params [?u]
      :where [[?j :job/unit-of-work ?u] (job/active ?j)]}
     {:name unit-of-work/held-by-an-ask :doc "an open ask holds it still" :params [?u]
      :where [[?a :operator-ask/status :open] (operator-ask/holds-still ?a ?u)]}
     {:name unit-of-work/predecessors-merged :doc "every unit it lands after has merged" :params [?u]
      :where [(not [?u :unit-of-work/lands-after ?b] (not [?b :unit-of-work/status :merged]))]}
     {:name unit-of-work/on-its-way :doc "it is on its way to main" :params [?u]
      :cases [{:case "its landing began" :where [[?u :unit-of-work/landing? true]]}
              {:case "its change is in the landing queue, and needs no work"
               :where [[?l :landing/unit-of-work ?u] [?l :landing/step ?s] [(not= ?s :needs-work)]]}]}
     {:name unit-of-work/session-ready :doc "its session is ready" :params [?u]
      :where [[?u :unit-of-work/session ?s] [?s :session/status :ready]]}]
    :lexicon/requirements
    [{:name unit-of-work/open :doc "It is open." :params [?u] :refusal :unit-not-open
      :holds [[?u :unit-of-work/status :open]]}
     {:name unit-of-work/not-held :doc "The person does not hold it." :params [?u] :refusal :unit-held
      :holds [[?u :unit-of-work/held? false]]}
     {:name unit-of-work/held :doc "The person holds it." :params [?u] :refusal :unit-not-held
      :holds [[?u :unit-of-work/held? true]]}
     {:name unit-of-work/idle :doc "None of its jobs is active." :params [?u] :refusal :unit-has-active-job
      :holds [(not (unit-of-work/busy ?u))]}
     {:name unit-of-work/no-unknowns :doc "No job of it left anything unknown." :params [?u] :refusal :unit-has-unknowns
      :holds [(not [?u :unit-of-work/unknowns _])]}
     {:name unit-of-work/free-of-asks :doc "No open ask holds it still." :params [?u] :refusal :unit-has-open-operator-ask
      :holds [(not (unit-of-work/held-by-an-ask ?u))]}
     {:name unit-of-work/session-ready :doc "Its session is ready." :params [?u] :refusal :session-not-ready
      :holds [(unit-of-work/session-ready ?u)]}
     {:name unit-of-work/after-its-predecessors :doc "Every unit it lands after has merged." :params [?u]
      :refusal :lands-after-unmerged :holds [(unit-of-work/predecessors-merged ?u)]}
     {:name unit-of-work/knows-the-unknown :doc "It holds that unknown." :params [?u ?key] :refusal :no-such-unknown
      :holds [[?u :unit-of-work/unknowns ?key]]}
     {:name unit-of-work/new-unknown :doc "It does not hold that unknown yet." :params [?u ?key] :refusal :already-unknown
      :holds [(not [?u :unit-of-work/unknowns ?key])]}
     {:name unit-of-work/startable :doc "A job may start in it: in this order, the first that fails is the refusal."
      :params [?u]
      :all [unit-of-work/open unit-of-work/not-held unit-of-work/no-unknowns unit-of-work/idle
            unit-of-work/free-of-asks unit-of-work/session-ready]}
     {:name landing-order/acyclic :doc "The order has no cycle." :params [?pairs] :refusal :order-has-a-cycle
      :holds [(not [(cyclic? ?pairs)])]}
     {:name landing-order/keeps-landings-ahead
      :doc "No unit already on its way to main is put after one that has not merged." :params [?pairs]
      :refusal :order-puts-a-landing-after-unmerged
      :holds [(not [(identity ?pairs) [?pair ...]] [(identity ?pair) [?b ?a]]
                   (unit-of-work/on-its-way ?a) (not [?b :unit-of-work/status :merged]))]}]
    :lexicon/actions
    [{:name :unit-of-work/open
      :doc "The conductor opens a unit on a goal in a project; its session is recorded with it, not yet up."
      :by :conductor
      :input [[:w ?w [:ref :workstream]] [:u ?u [:mint :unit-of-work]]
              [:project ?p [:schema [:enum "p1" "p2"]]] [:goal ?g [:schema :text]]]
      :where [[?w :workstream/units-opened ?n] [(inc ?n) ?next]]
      :requires [(workstream/not-closed ?w)]
      :effects [[:set ?w :workstream/units-opened ?next]
                [:when [(not [?p :project/id _])] [:create ?p :project {}]]
                [:create ?u :unit-of-work {:unit-of-work/workstream ?w :unit-of-work/project ?p :unit-of-work/goal ?g
                                           :unit-of-work/opened ?n :unit-of-work/status :open :unit-of-work/held? false
                                           :unit-of-work/landing? false :unit-of-work/session ?u}]
                [:create ?u :session {:session/unit-of-work ?u :session/status :none}]]
      :enacts {:command :open-unit :keys {:u :unit :project :project :goal :goal}}}

     {:name :unit-of-work/retract
      :doc "The conductor retracts an open unit's goal while none of its jobs is active."
      :by :conductor
      :input [[:u ?u [:ref :unit-of-work]]]
      :requires [(unit-of-work/open ?u) (unit-of-work/idle ?u) (landing/no-push-of-it ?u)]
      :moves {?u {:unit-of-work/status [:open :retracted]}}
      :enacts {:command :retract-unit-goal :keys {:u :unit}}}

     {:name :unit-of-work/hold
      :doc "The person holds a unit still: its active job is cancelled, and any ask binding one of its calls withdrawn."
      :by :person
      :input [[:u ?u [:ref :unit-of-work]]]
      :requires [(unit-of-work/not-held ?u)]
      :moves {?u {:unit-of-work/held? [false true]}}
      :enacts {:command :hold-unit :keys {:u :unit}}}

     {:name :unit-of-work/release
      :doc "The person lets a held unit go; the conductor hears it."
      :by :person
      :input [[:u ?u [:ref :unit-of-work]]]
      :requires [(unit-of-work/held ?u)]
      :moves {?u {:unit-of-work/held? [true false]}}
      :enacts {:command :release-unit :keys {:u :unit}}}

     {:name :unit-of-work/set-landing-order
      :doc "The conductor replaces the landing order with a set of (before, after) pairs."
      :by :conductor
      :input [[:pairs ?pairs [:pairs :unit-of-work {:max 3}]]]
      :requires [(landing-order/acyclic ?pairs) (landing-order/keeps-landings-ahead ?pairs)]
      :effects [[:for-each [[?x :unit-of-work/lands-after ?y]] [:remove ?x :unit-of-work/lands-after ?y]]
                [:for-each [[(identity ?pairs) [?pair ...]] [(identity ?pair) [?b ?a]]] [:add ?a :unit-of-work/lands-after ?b]]]
      :enacts {:command :set-landing-order :keys {:pairs :pairs}}}

     {:name :unit-of-work/begin-landing
      :doc "The conductor starts an open unit landing, once every unit it lands after has merged."
      :by :conductor
      :input [[:u ?u [:ref :unit-of-work]]]
      :requires [(unit-of-work/open ?u) (unit-of-work/after-its-predecessors ?u)]
      :moves {?u {:unit-of-work/landing? #{[false true] [true true]}}}
      :enacts {:command :begin-landing :keys {:u :unit}}}

     {:name :unit-of-work/record-merge
      :doc "A job records that the unit merged: an observed fact, recorded whatever the landing order — but not while a push of its queued change waits for main's answer, which the queue reads and records."
      :by :job
      :input [[:u ?u [:ref :unit-of-work]]]
      :requires [(unit-of-work/open ?u) (landing/no-push-of-it ?u)]
      :moves {?u {:unit-of-work/status [:open :merged] :unit-of-work/landing? #{[true false] [false false]}}}
      :enacts {:command :record-merge :keys {:u :unit}}}

     {:name :unit-of-work/record-unknown
      :doc "The conductor records something a job of the unit may have done that nobody observed; it hears it."
      :by :conductor
      :input [[:u ?u [:ref :unit-of-work]] [:key ?key [:schema [:enum "k1" "k2"]]]]
      :requires [(unit-of-work/new-unknown ?u ?key)]
      :effects [[:add ?u :unit-of-work/unknowns ?key]
                [:create _ :inbox-item {:inbox-item/kind :unknown :inbox-item/unit ?u :inbox-item/status :unheard}]]
      :enacts {:command :record-unknown :keys {:u :unit :key :key}}}

     {:name :unit-of-work/settle-unknown
      :doc "The conductor settles one thing a job of the unit left unknown, saying how."
      :by :conductor
      :input [[:u ?u [:ref :unit-of-work]] [:key ?key [:one-of :unit-of-work/unknowns]]]
      :requires [(unit-of-work/knows-the-unknown ?u ?key)]
      :effects [[:remove ?u :unit-of-work/unknowns ?key]]
      :enacts {:command :settle-unknown :keys {:u :unit :key :key} :const {:how "checked"}}}]

    :lexicon/consequences
    [{:name :unit-of-work/hold-withdraws-its-asks
      :doc "A hold withdraws every open ask binding a call of the unit's active jobs, refusing all its calls as taken over."
      :when [:becomes ?u :unit-of-work/held? true]
      :order 1
      :where [[?j :job/unit-of-work ?u] (job/active ?j) [?a :operator-ask/binds ?j] [?a :operator-ask/status :open]]
      :moves {?a {:operator-ask/status [:open :withdrawn]}}
      :then [[:for-each [[?a :operator-ask/binds ?k] [?k :job/status :asked]]
              [:move ?k :job/status [:asked :resolved]]
              [:retract ?k :job/call] [:set ?k :job/resolution :refused] [:set ?k :job/reply :taken-over]]]}

     {:name :unit-of-work/hold-cancels-its-job
      :doc "A hold cancels the unit's active job."
      :when [:becomes ?u :unit-of-work/held? true]
      :order 2
      :where [[?j :job/unit-of-work ?u] (job/active ?j)]
      :moves {?j {:job/status [#{:running :asked :resolved} :cancelled]}}
      :then [[:retract ?j :job/call]]}

     {:name :unit-of-work/release-is-heard
      :doc "The conductor hears that the person let a unit go."
      :when [:becomes ?u :unit-of-work/held? false]
      :then [[:create _ :inbox-item {:inbox-item/kind :unit-released :inbox-item/unit ?u :inbox-item/status :unheard}]]}

     {:name :unit-of-work/merge-spends-the-merge-grant
      :doc "A merge spends the workstream's merge grant, unless another unit's change is queued under it."
      :when [:becomes ?u :unit-of-work/status :merged]
      :order 1
      :where [[?g :grant/kind :merge] (not [?l :landing/unit-of-work ?v] [(not= ?u ?v)])]
      :then [[:delete ?g :grant]]}

     {:name :unit-of-work/retracting-a-queued-one-spends-its-land
      :doc "Retracting a unit whose change is queued spends the Land it was queued under."
      :when [:becomes ?u :unit-of-work/status :retracted]
      :order 1
      :where [[?l :landing/unit-of-work ?u] [?g :grant/kind :merge]]
      :then [[:delete ?g :grant]]}

     {:name :unit-of-work/merge-is-heard
      :doc "The conductor hears that a unit merged."
      :when [:becomes ?u :unit-of-work/status :merged]
      :order 2
      :then [[:create _ :inbox-item {:inbox-item/kind :unit-merged :inbox-item/unit ?u :inbox-item/status :unheard}]]}]

    :lexicon/obligations
    [{:name :unit-of-work/owes-settling-its-unknowns
      :doc "The conductor owes settling each unknown a job left on a unit."
      :actor :conductor
      :whenever [[?u :unit-of-work/unknowns ?key]]
      :owes [[:unit-of-work/settle-unknown {:u ?u :key ?key}]]}]

    :lexicon/invariants
    [{:name :unit-of-work/one-active-job :system :unit-has-two-active-jobs
      :doc "A unit has at most one active job."
      :about [?u :unit-of-work]
      :violation [[?j1 :job/unit-of-work ?u] (job/active ?j1) [?j2 :job/unit-of-work ?u] (job/active ?j2) [(not= ?j1 ?j2)]]}
     {:name :unit-of-work/held-runs-nothing :system :held-unit-has-active-job
      :doc "A held unit has no active job."
      :about [?u :unit-of-work]
      :violation [[?u :unit-of-work/held? true] (unit-of-work/busy ?u)]}
     {:name :unit-of-work/lands-after-its-predecessors :system :landed-before-predecessor
      :doc "A unit on its way to main has every unit it lands after merged."
      :about [?u :unit-of-work]
      :violation [(unit-of-work/on-its-way ?u) (not (unit-of-work/predecessors-merged ?u))]}
     {:name :unit-of-work/held-still-by-its-asks :system :ask-concerns-a-running-unit
      :doc "No job runs in a unit an open ask holds still."
      :about [?u :unit-of-work]
      :violation [(unit-of-work/held-by-an-ask ?u) [?j :job/unit-of-work ?u] [?j :job/status :running]]}]})

(def scenario
  '{:lexicon/scenario "a unit lands only after the units ordered before it have merged"
    :steps [[:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:unit-of-work/open {:w "ws" :u "u2" :project "p1" :goal "go"}]
            [:unit-of-work/set-landing-order {:pairs [["u1" "u2"]]}]
            [:unit-of-work/begin-landing {:u "u2"} :refused :lands-after-unmerged]
            [:unit-of-work/begin-landing {:u "u1"}]
            [:unit-of-work/record-merge {:u "u1"}]
            [:unit-of-work/begin-landing {:u "u2"}]]
    :then [[["u1" :unit-of-work/status :merged]] [["u1" :unit-of-work/landing? false]] [["u2" :unit-of-work/landing? true]]]})

(def unknowns
  '{:lexicon/scenario "nothing starts in a unit until what its jobs left unknown is settled"
    :steps [[:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:session/came-up {:s "u1" :cwd "/w/a"}]
            [:unit-of-work/record-unknown {:u "u1" :key "k1"}]
            [:unit-of-work/record-unknown {:u "u1" :key "k1"} :refused :already-unknown]
            [:job/start-in-unit {:j "j1" :u "u1" :instructions "go"} :refused :unit-has-unknowns]
            [:unit-of-work/settle-unknown {:u "u1" :key "k1"}]
            [:job/start-in-unit {:j "j1" :u "u1" :instructions "go"}]]
    :then [[["j1" :job/status :running]] [(not [_ :unit-of-work/unknowns _])]]})

(def held
  '{:lexicon/scenario "a hold withdraws the ask binding its job's call and cancels the job"
    :steps [[:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:session/came-up {:s "u1" :cwd "/w/a"}]
            [:job/start-in-unit {:j "j1" :u "u1" :instructions "go"}]
            [:job/asked {:j "j1" :call {:call/key "c1" :call/question "Which way?" :call/explored "looked" :call/options ["go"]}}]
            [:operator-ask/raise {:a "a1" :js #{"j1"} :c nil
                                  :content {:ask/question "Which way?" :ask/explored "both asked" :ask/options ["yes"]}}]
            [:unit-of-work/hold {:u "u1"}]
            [:job/start-in-unit {:j "j2" :u "u1" :instructions "go"} :refused :unit-held]]
    :then [[["a1" :operator-ask/status :withdrawn]]
           [["j1" :job/status :cancelled] ["j1" :job/reply :taken-over]]]})
