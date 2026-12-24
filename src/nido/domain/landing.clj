(ns nido.domain.landing
  "A landing: a workstream's one change in the landing queue, on its way to main under the person's
   Land. It is prepared, landed and pushed by jobs nido starts itself, and nobody hears of it unless
   it needs somebody: what its attempt came to decides what follows. It leaves the queue when its
   unit merges, or when the Land it stands on is taken back.")

(def Landing
  [:map
   [:landing/id :string]
   [:landing/unit-of-work {:lexicon/ref :unit-of-work :lexicon/card [1 1] :doc "the unit whose change it is"} :string]
   [:landing/step {:doc "where it is on its way to main. Interrupted and withdrawn are passed through: nothing is ever left standing in them"
                   :lexicon/lifecycle
                   {:doc "prepared outside the merge lane, landed inside it; an interruption puts it back to wait, and what needs work leaves the queue's path until it is queued again"
                    :initial #{:waiting}
                    :edges {:waiting     #{:preparing :needs-work :withdrawn}
                            :preparing   #{:ready :interrupted :needs-work :withdrawn}
                            :ready       #{:landing :needs-work :withdrawn}
                            :landing     #{:pushing :waiting :interrupted :needs-work :withdrawn}
                            :pushing     #{:landing :interrupted :needs-work :withdrawn}
                            :interrupted #{:waiting :asks-person}
                            :needs-work  #{:waiting :withdrawn}
                            :asks-person #{:waiting :withdrawn}}
                    :terminal #{:withdrawn}}}
    [:enum :waiting :preparing :ready :landing :pushing :interrupted :needs-work :asks-person :withdrawn]]
   [:landing/interruptions {:doc "how many attempts in a row ended with no answer about the change"} :int]
   [:landing/push-unanswered? {:doc "a push of it was admitted, and what main answered is not known yet"} :boolean]
   [:landing/push-taken? {:doc "main was found to hold that push, and the services are owed an upgrade onto it, though the landing has yet to be recorded"} :boolean]])

(def behaviour
  '{:lexicon/behaviour :landing
    :lexicon/doc "The workstream's one change in the landing queue, which nido brings to main by itself under the person's Land."
    :lexicon/queries
    [{:name landing/moving :doc "the queue moves the unit's change on by itself" :params [?l ?u]
      :where [[?l :landing/unit-of-work ?u] [?l :landing/step ?s]
              [(contains? #{:waiting :preparing :ready :landing :pushing} ?s)]]}
     {:name landing/attempted :doc "an attempt at it is under way" :params [?l ?u]
      :where [[?l :landing/unit-of-work ?u] [?l :landing/step ?s] [(contains? #{:preparing :landing :pushing} ?s)]]}
     {:name landing/next
      :doc "the unit a Land queues: open, after no unmerged unit, the earliest opened of those" :params [?w ?u]
      :where [[?u :unit-of-work/workstream ?w] [?u :unit-of-work/status :open] (unit-of-work/predecessors-merged ?u)
              [?u :unit-of-work/opened ?n]
              (not [?v :unit-of-work/status :open] (unit-of-work/predecessors-merged ?v) [?v :unit-of-work/opened ?m]
                   [(< ?m ?n)])]}
     {:name landing/step-ended :doc "the item says that a step's own job ended, which the queue reads" :params [?i]
      :where [[?i :inbox-item/kind :job-ended] [?i :inbox-item/job ?j] [?j :job/landing _]]}
     {:name landing/needs-somebody :doc "what the item says needs a person or an agent before the change can land"
      :params [?i]
      :cases [{:case "a question, something unknown, a session that did not come up"
               :where [[?i :inbox-item/kind ?k] [(contains? #{:job-asked :unknown :session-failed} ?k)]]}
              {:case "a job of the unit that failed"
               :where [[?i :inbox-item/kind :job-ended] (not (landing/step-ended ?i))
                       [?i :inbox-item/job ?j] [?j :job/status :failed]]}
              {:case "a job of the unit that left unknown what it did"
               :where [[?i :inbox-item/kind :job-ended] (not (landing/step-ended ?i))
                       [?i :inbox-item/job ?j] [?j :job/attempt ?n] [?j :job/unit-of-work ?u]
                       [(str "job " ?j " attempt " ?n) ?key] [?u :unit-of-work/unknowns ?key]]}]}]
    :lexicon/requirements
    [{:name landing/queued :doc "The unit's change is the one in the queue." :params [?u] :refusal :change-not-queued
      :holds [[?l :landing/unit-of-work ?u]]}
     {:name landing/waits :doc "It waits to be prepared." :params [?u] :refusal :landing-step-does-not-follow
      :holds [[?l :landing/unit-of-work ?u] [?l :landing/step :waiting]]}
     {:name landing/is-ready :doc "It is prepared." :params [?u] :refusal :landing-step-does-not-follow
      :holds [[?l :landing/unit-of-work ?u] [?l :landing/step :ready]]}
     {:name landing/is-being-prepared :doc "It is being prepared." :params [?u] :refusal :landing-step-does-not-follow
      :holds [[?l :landing/unit-of-work ?u] [?l :landing/step :preparing]]}
     {:name landing/is-being-landed :doc "It is in the merge lane, and not being pushed." :params [?u]
      :refusal :landing-step-does-not-follow
      :holds [[?l :landing/unit-of-work ?u] [?l :landing/step :landing]]}
     {:name landing/is-attempted :doc "An attempt at it is under way." :params [?u] :refusal :landing-step-does-not-follow
      :holds [(landing/attempted ?l ?u)]}
     {:name landing/its-job :doc "The job is a step of this landing, and runs." :params [?u ?j] :refusal :not-its-landing-job
      :holds [[?j :job/unit-of-work ?u] [?j :job/landing _] [?j :job/status :running]]}
     {:name landing/push-admitted :doc "The push main answered was admitted." :params [?u] :refusal :push-not-admitted
      :holds [[?l :landing/unit-of-work ?u] [?l :landing/push-unanswered? true]]}
     {:name landing/push-named :doc "A push of it waits for main's answer." :params [?u] :refusal :no-such-push
      :holds [[?l :landing/unit-of-work ?u] [?l :landing/push-unanswered? true]]}
     {:name landing/push-not-yet-taken :doc "That main holds the push was not reported before." :params [?u] :refusal :push-already-taken
      :holds [(not [?l :landing/unit-of-work ?u] [?l :landing/push-taken? true])]}
     {:name landing/no-push-of-it :doc "No push of the unit's change waits for main's answer." :params [?u] :refusal :push-begun
      :holds [(not [?l :landing/unit-of-work ?u] [?l :landing/push-unanswered? true])]}
     {:name landing/grant-not-being-pushed :doc "No push made under the grant waits for main's answer." :params [?k]
      :refusal :push-begun
      :holds [(not [(= ?k :merge)] [?l :landing/push-unanswered? true])]}
     {:name landing/ask-lets-go
      :doc "The answer keeps the change in the queue, or no push of it waits for main's answer." :params [?a ?x]
      :refusal :push-begun
      :holds [(not [?a :operator-ask/kind :landing-interrupted] [(not= ?x "Try the landing again")]
                   [?l :landing/push-unanswered? true])]}
     {:name landing/no-other-queued :doc "No other unit's change is in the queue." :params [?u] :refusal :another-change-queued
      :holds [(not [?l :landing/unit-of-work ?v] [(not= ?u ?v)])]}
     {:name landing/not-already-queued :doc "It is not in the queue, or needs work there." :params [?u] :refusal :already-queued
      :holds [(not [?l :landing/unit-of-work ?u] [?l :landing/step ?s] [(not= ?s :needs-work)])]}
     {:name landing/kept-somewhere :doc "The workstream is recorded, so an attempt can be kept on it." :params [?w]
      :refusal :nothing-to-record
      :holds [[?w :workstream/recorded? true] [?w :workstream/discarded? false]]}
     {:name landing/owed-an-upgrade :doc "The services are owed an upgrade onto one of the commits." :params [?w ?cs]
      :refusal :no-such-landing-owed
      :holds [[(identity ?cs) [?c ...]] [?w :workstream/unpaid-landings ?c]]}]
    :lexicon/actions
    [{:name :landing/queue
      :doc "The conductor's unit puts its change in the queue under the Land already given: the first time, or again once its work is done."
      :by :conductor
      :input [[:u ?u [:ref :unit-of-work]]]
      :where [[?u :unit-of-work/workstream ?w]]
      :requires [(workstream/not-closed ?w) (grant/held :merge) (workstream/pushes-main ?w) (unit-of-work/open ?u)
                 (landing/no-other-queued ?u) (landing/not-already-queued ?u)
                 (unit-of-work/after-its-predecessors ?u)]
      :cases [{:case "it needed work: it waits again, its interruptions forgotten"
               :where [[?l :landing/unit-of-work ?u]]
               :moves {?l {:landing/step [:needs-work :waiting]}}
               :effects [[:set ?l :landing/interruptions 0]]}
              {:case "it is not in the queue: it joins it"
               :where [(not [?l :landing/unit-of-work ?u])]
               :effects [[:create _ :landing {:landing/unit-of-work ?u :landing/step :waiting :landing/interruptions 0
                                              :landing/push-unanswered? false :landing/push-taken? false}]]}]
      :enacts {:command :queue-landing :keys {:u :unit}}}

     {:name :landing/prepare
      :doc "Control starts the job that prepares a waiting change."
      :by :control
      :input [[:j ?j [:mint :job]] [:u ?u [:ref :unit-of-work]]]
      :where [[?u :unit-of-work/workstream ?w]]
      :requires [(workstream/not-closed ?w) (landing/queued ?u) (landing/waits ?u) (unit-of-work/startable ?u)]
      :effects [[:create ?j :job {:job/unit-of-work ?u :job/status :running :job/attempt 1 :job/landing :prepare}]
                [:for-each [[?u :unit-of-work/session ?s] [?s :session/cwd ?cwd]] [:set ?j :job/cwd ?cwd]]
                [:for-each [[?l :landing/unit-of-work ?u]] [:move ?l :landing/step [:waiting :preparing]]]]
      :enacts {:command :start-job :keys {:j :job :u :unit}
               :const {:landing :prepare :spec {:executor :command :argv ["bb"] :cwd "/w" :job-type :landing-prepare}}}}

     {:name :landing/land
      :doc "Control starts the job that lands a prepared change."
      :by :control
      :input [[:j ?j [:mint :job]] [:u ?u [:ref :unit-of-work]]]
      :where [[?u :unit-of-work/workstream ?w]]
      :requires [(workstream/not-closed ?w) (landing/queued ?u) (landing/is-ready ?u) (unit-of-work/startable ?u)]
      :effects [[:create ?j :job {:job/unit-of-work ?u :job/status :running :job/attempt 1 :job/landing :land}]
                [:for-each [[?u :unit-of-work/session ?s] [?s :session/cwd ?cwd]] [:set ?j :job/cwd ?cwd]]
                [:for-each [[?l :landing/unit-of-work ?u]] [:move ?l :landing/step [:ready :landing]]]]
      :enacts {:command :start-job :keys {:j :job :u :unit}
               :const {:landing :land :spec {:executor :command :argv ["bb"] :cwd "/w" :job-type :landing}}}}

     {:name :landing/prepared
      :doc "A preparation reports the change ready: rebased onto main and checked there."
      :by :job
      :input [[:u ?u [:ref :unit-of-work]] [:j ?j [:ref :job]]]
      :requires [(landing/queued ?u) (landing/its-job ?u ?j) (landing/is-being-prepared ?u)]
      :effects [[:for-each [[?l :landing/unit-of-work ?u]] [:move ?l :landing/step [:preparing :ready]]]]
      :enacts {:command :record-landing-prepared :keys {:u :unit :j :job} :const {:onto "m" :tip "t"}}}

     {:name :landing/prepare-again
      :doc "A landing sends the change back to be prepared: main moved under it, or a review spoke since, and the check no longer clears."
      :by :job
      :input [[:u ?u [:ref :unit-of-work]] [:j ?j [:ref :job]]]
      :requires [(landing/queued ?u) (landing/its-job ?u ?j) (landing/is-being-landed ?u)]
      :effects [[:for-each [[?l :landing/unit-of-work ?u]] [:move ?l :landing/step [:landing :waiting]]]]
      :enacts {:command :prepare-landing-again :keys {:u :unit :j :job} :const {:words "main moved"}}}

     {:name :landing/admit-push
      :doc "A landing asks before it pushes; from then until main's answer is known nobody can take the change back."
      :by :job
      :input [[:u ?u [:ref :unit-of-work]] [:j ?j [:ref :job]]]
      :requires [(grant/held :merge) (landing/queued ?u) (landing/its-job ?u ?j) (landing/is-being-landed ?u)]
      :effects [[:for-each [[?l :landing/unit-of-work ?u]]
                 [:move ?l :landing/step [:landing :pushing]] [:set ?l :landing/push-unanswered? true]
                 [:set ?l :landing/push-taken? false]]]
      :enacts {:command :admit-push :keys {:u :unit :j :job} :const {:commit "c"}}}

     {:name :landing/push-refused
      :doc "A landing reports that main did not take the push."
      :by :job
      :input [[:u ?u [:ref :unit-of-work]] [:j ?j [:ref :job]]]
      :requires [(landing/queued ?u) (landing/its-job ?u ?j) (landing/push-named ?u)]
      :effects [[:for-each [[?l :landing/unit-of-work ?u]] [:set ?l :landing/push-unanswered? false]
                 [:set ?l :landing/push-taken? false]]
                [:for-each [[?l :landing/unit-of-work ?u] [?l :landing/step :pushing]]
                 [:move ?l :landing/step [:pushing :landing]]]]
      :enacts {:command :record-push-refused :keys {:u :unit :j :job} :const {:commit "c"}}}

     {:name :landing/push-taken
      :doc "A landing reports that main holds its push, before it records the landing: the services are owed an upgrade onto it from then on, whether or not recording it succeeds."
      :by :job
      :input [[:u ?u [:ref :unit-of-work]] [:j ?j [:ref :job]]]
      :where [[?u :unit-of-work/workstream ?w]]
      :requires [(landing/queued ?u) (landing/its-job ?u ?j) (landing/push-named ?u) (landing/push-not-yet-taken ?u)]
      :effects [[:add ?w :workstream/unpaid-landings "c"] [:remove ?w :workstream/failed-upgrades "c"]
                [:for-each [[?l :landing/unit-of-work ?u]] [:set ?l :landing/push-taken? true]]]
      :enacts {:command :record-push-taken :keys {:u :unit :j :job} :const {:commit "c"}}}

     {:name :landing/landed
      :doc "A landing reports that main took the change: its unit merged, and the services are owed an upgrade onto it, unless its push being taken owed it already."
      :by :job
      :input [[:u ?u [:ref :unit-of-work]] [:j ?j [:ref :job]]]
      :where [[?u :unit-of-work/workstream ?w]]
      :requires [(landing/queued ?u) (landing/its-job ?u ?j) (landing/push-admitted ?u) (landing/is-attempted ?u)]
      :moves {?u {:unit-of-work/status [:open :merged] :unit-of-work/landing? #{[true false] [false false]}}}
      :effects [[:for-each [[?l :landing/unit-of-work ?u] (not [?l :landing/push-taken? true])]
                 [:add ?w :workstream/unpaid-landings "c"] [:remove ?w :workstream/failed-upgrades "c"]]]
      :enacts {:command :end-landing :keys {:u :unit :j :job}
               :const {:outcome {:outcome :landed :commit "c" :flaky [] :ms {}}}}}

     {:name :landing/needs-work
      :doc "An attempt reports that only a change to the work can land it; the conductor hears why."
      :by :job
      :input [[:u ?u [:ref :unit-of-work]] [:j ?j [:ref :job]]]
      :requires [(landing/queued ?u) (landing/its-job ?u ?j) (landing/is-attempted ?u)]
      :effects [[:for-each [[?l :landing/unit-of-work ?u]]
                 [:move ?l :landing/step [#{:preparing :landing :pushing} :needs-work]]
                 [:set ?l :landing/interruptions 0] [:set ?l :landing/push-unanswered? false]
                 [:set ?l :landing/push-taken? false]]
                [:create _ :inbox-item {:inbox-item/kind :landing-needs-work :inbox-item/unit ?u :inbox-item/status :unheard}]]
      :enacts {:command :end-landing :keys {:u :unit :j :job}
               :const {:outcome {:outcome :needs-work :cause :tests-red :words "red" :ms {}}}}}

     {:name :landing/interrupted
      :doc "An attempt reports that it ended with no answer about the change."
      :by :job
      :input [[:u ?u [:ref :unit-of-work]] [:j ?j [:ref :job]]]
      :requires [(landing/queued ?u) (landing/its-job ?u ?j) (landing/is-attempted ?u)]
      :effects [[:for-each [[?l :landing/unit-of-work ?u]]
                 [:move ?l :landing/step [#{:preparing :landing :pushing} :interrupted]]]]
      :enacts {:command :end-landing :keys {:u :unit :j :job}
               :const {:outcome {:outcome :interrupted :cause :timed-out :words "late" :ms {}}}}}

     {:name :landing/landed-by-hand
      :doc "The person records a landing they ran themselves: the services are owed an upgrade onto it, as after any."
      :by :person
      :input [[:w ?w [:ref :workstream]] [:commit ?c [:schema [:enum "c1" "c2"]]]]
      :effects [[:add ?w :workstream/unpaid-landings ?c] [:remove ?w :workstream/failed-upgrades ?c]]
      :enacts {:command :record-hand-landing :keys {:commit [:outcome :commit]}
               :const {:outcome {:outcome :landed :flaky [] :ms {}}}}}

     {:name :landing/refused-by-hand
      :doc "The person records a landing they ran themselves that did not land: kept on the workstream, and nothing follows."
      :by :person
      :input [[:w ?w [:ref :workstream]]]
      :requires [(landing/kept-somewhere ?w)]
      :enacts {:command :record-hand-landing
               :const {:outcome {:outcome :needs-work :cause :conflict :words "conflict" :ms {}}}}}

     {:name :landing/upgrade-answered
      :doc "Control reports how the upgrade onto some landed commits went: paid, or failed and waiting for a newer landing."
      :by :control
      :input [[:w ?w [:ref :workstream]] [:commits ?cs [:schema [:enum ["c"] ["c1"] ["c" "c1" "c2"]]]]
              [:paid? ?paid [:schema :boolean]]]
      :requires [(landing/owed-an-upgrade ?w ?cs)]
      :effects [[:for-each [[(identity ?cs) [?c ...]] [?w :workstream/unpaid-landings ?c] [(true? ?paid)]]
                 [:remove ?w :workstream/unpaid-landings ?c] [:remove ?w :workstream/failed-upgrades ?c]]
                [:for-each [[(identity ?cs) [?c ...]] [?w :workstream/unpaid-landings ?c] (not [(true? ?paid)])]
                 [:add ?w :workstream/failed-upgrades ?c]]]
      :enacts {:command :answer-upgrade :keys {:commits :commits :paid? :paid?}}}]

    :lexicon/consequences
    [{:name :landing/a-land-queues-its-change
      :doc "A Land on a workstream that pushes main queues the change that lands next."
      :when [:completed :grant/give {:kind :merge}]
      :order 1
      :where [[?w :workstream/lands-by :push-main] (not [?l :landing/unit-of-work _]) (landing/next ?w ?u)]
      :then [[:create _ :landing {:landing/unit-of-work ?u :landing/step :waiting :landing/interruptions 0
                                  :landing/push-unanswered? false :landing/push-taken? false}]]}

     {:name :landing/what-needs-somebody-stops-it
      :doc "Something about its unit that needs a person or an agent takes the change off the queue's path, unless its push has begun."
      :when [:created ?i :inbox-item]
      :order 1
      :where [[?i :inbox-item/unit ?u] (landing/moving ?l ?u) (not [?l :landing/push-unanswered? true])
              (landing/needs-somebody ?i)]
      :moves {?l {:landing/step [#{:waiting :preparing :ready :landing} :needs-work]}}}

     {:name :landing/nothing-else-of-it-is-heard
      :doc "While the queue moves a unit's change on, the conductor hears nothing of the unit but its merge, and never that a step's job ended."
      :when [:created ?i :inbox-item]
      :order 2
      :where [[?i :inbox-item/unit ?u] [?i :inbox-item/kind ?k] [(not= ?k :unit-merged)]
              (or-join [?i ?u] (landing/moving ?l ?u) (landing/step-ended ?i))]
      :then [[:delete ?i :inbox-item]]}

     {:name :landing/a-silent-end-is-an-interruption
      :doc "A step's job that ended without having said how the attempt went leaves it interrupted."
      :when [:becomes ?j :job/status #{:completed :failed :cancelled}]
      :order 5
      :where [[?j :job/landing _] [?j :job/unit-of-work ?u] (landing/attempted ?l ?u)]
      :moves {?l {:landing/step [#{:preparing :landing :pushing} :interrupted]}}}

     {:name :landing/an-interruption-is-tried-again
      :doc "An interrupted change waits to be tried again, while its interruptions in a row are fewer than five."
      :when [:becomes ?l :landing/step :interrupted]
      :order 1
      :where [[?l :landing/interruptions ?n] [(inc ?n) ?m] [(< ?m 5)]]
      :moves {?l {:landing/step [:interrupted :waiting]}}
      :then [[:set ?l :landing/interruptions ?m]]}

     {:name :landing/the-fifth-interruption-asks-the-person
      :doc "At the fifth interruption in a row the person is asked whether to try it again."
      :when [:becomes ?l :landing/step :interrupted]
      :order 2
      :where [[?l :landing/step :interrupted] [?l :landing/unit-of-work ?u] [?l :landing/interruptions ?n] [(inc ?n) ?m]]
      :moves {?l {:landing/step [:interrupted :asks-person]}}
      :then [[:set ?l :landing/interruptions ?m]
             [:create _ :operator-ask {:operator-ask/status :open :operator-ask/kind :landing-interrupted
                                       :operator-ask/concerns ?u}]]}

     {:name :landing/leaves-with-its-unit
      :doc "A change whose unit merged or was retracted leaves the queue."
      :when [:becomes ?u :unit-of-work/status #{:merged :retracted}]
      :order 3
      :where [[?l :landing/unit-of-work ?u]]
      :moves {?l {:landing/step [#{:waiting :preparing :ready :landing :pushing :needs-work :asks-person} :withdrawn]}}}

     {:name :landing/withdrawal-takes-back-its-steps-asks
      :doc "Withdrawing a change withdraws every open ask binding a call of its unfinished step, refusing all its calls."
      :when [:becomes ?l :landing/step :withdrawn]
      :order 1
      :where [[?l :landing/unit-of-work ?u] (not [?l :landing/push-unanswered? true])
              [?j :job/unit-of-work ?u] [?j :job/landing _] (job/active ?j)
              [?a :operator-ask/binds ?j] [?a :operator-ask/status :open]]
      :moves {?a {:operator-ask/status [:open :withdrawn]}}
      :then [[:for-each [[?a :operator-ask/binds ?k] [?k :job/status :asked]]
              [:move ?k :job/status [:asked :resolved]]
              [:retract ?k :job/call] [:set ?k :job/resolution :refused] [:set ?k :job/reply :landing-withdrawn]]]}

     {:name :landing/withdrawal-cancels-its-step
      :doc "Withdrawing a change cancels its unfinished step, running or stopped on a call, unless its push had begun."
      :when [:becomes ?l :landing/step :withdrawn]
      :order 2
      :where [[?l :landing/unit-of-work ?u] (not [?l :landing/push-unanswered? true])
              [?j :job/unit-of-work ?u] [?j :job/landing _] (job/active ?j)]
      :moves {?j {:job/status [#{:running :asked :resolved} :cancelled]}}
      :then [[:retract ?j :job/call]]}

     {:name :landing/withdrawn-is-gone
      :doc "A withdrawn change is gone, and a question about it is taken back."
      :when [:becomes ?l :landing/step :withdrawn]
      :order 3
      :then [[:delete ?l :landing]
             [:for-each [[?a :operator-ask/kind :landing-interrupted] [?a :operator-ask/status :open]]
              [:move ?a :operator-ask/status [:open :withdrawn]]]]}

     {:name :landing/the-last-one-closes-the-workstream
      :doc "A workstream whose last open unit landed from the queue is closed, its watches with it, and what waited on an answer is settled as any close settles it."
      :when [:completed :landing/landed {:u ?u}]
      :order 9
      :where [[?u :unit-of-work/workstream ?w] (not [?v :unit-of-work/status :open])]
      :moves {?w {:workstream/closed? [false true]}}
      :then [[:for-each [[?x :watch/id _]] [:delete ?x :watch]]
             [:for-each [[?j :job/status :asked]] [:move ?j :job/status [:asked :cancelled]] [:retract ?j :job/call]]
             [:for-each [[?k :job/status :resolved]] [:move ?k :job/status [:resolved :cancelled]]]
             [:for-each [[?a :operator-ask/status :open]] [:move ?a :operator-ask/status [:open :withdrawn]]]]}]

    :lexicon/obligations
    [{:name :landing/owes-a-preparation
      :doc "Control owes every waiting change a preparation."
      :actor :control
      :whenever [[?l :landing/step :waiting] [?l :landing/unit-of-work ?u]]
      :owes [[:landing/prepare {:u ?u}]]}
     {:name :landing/owes-a-landing
      :doc "Control owes every prepared change a landing."
      :actor :control
      :whenever [[?l :landing/step :ready] [?l :landing/unit-of-work ?u]]
      :owes [[:landing/land {:u ?u}]]}
     {:name :landing/owes-how-it-went
      :doc "A step's job owes saying how the attempt went."
      :actor :job
      :whenever [(landing/attempted ?l ?u) [?j :job/unit-of-work ?u] [?j :job/landing _] [?j :job/status :running]]
      :owes [[:landing/prepared {:u ?u :j ?j}] [:landing/prepare-again {:u ?u :j ?j}] [:landing/landed {:u ?u :j ?j}]
             [:landing/needs-work {:u ?u :j ?j}] [:landing/interrupted {:u ?u :j ?j}] [:landing/admit-push {:u ?u :j ?j}]
             [:landing/push-taken {:u ?u :j ?j}]]}
     {:name :landing/owes-the-upgrade
      :doc "Control owes the services an upgrade onto every commit that landed, unless one onto it failed."
      :actor :control
      :whenever [[?w :workstream/unpaid-landings ?c] (not [?w :workstream/failed-upgrades ?c])]
      :owes [[:landing/upgrade-answered {:w ?w :commits ["c" "c1" "c2"]}]]}]

    :lexicon/invariants
    [{:name :landing/stands-on-a-land
      :doc "A change is in the queue only under a Land not yet spent."
      :about [?l :landing]
      :violation [[?l :landing/step _] (not [?g :grant/kind :merge])]}
     {:name :landing/one-at-a-time
      :doc "A workstream has at most one change in the queue."
      :about [?l :landing]
      :violation [[?l :landing/step _] [?m :landing/step _] [(not= ?l ?m)]]}
     {:name :landing/of-an-open-unit
      :doc "Only an open unit's change is in the queue."
      :about [?l :landing]
      :violation [[?l :landing/unit-of-work ?u] (not [?u :unit-of-work/status :open])]}]})

(def landed
  '{:lexicon/scenario "a Land queues the change, which lands by itself with nothing for the conductor but its merge"
    :steps [[:workstream/create {:w "ws" :project :nido :lands :push-main}]
            [:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:session/came-up {:s "u1" :cwd "/w/a"}]
            [:job/start-conductor-turn {:j "k1" :w "ws"}]
            [:job/ended {:j "k1" :outcome :completed :actions-unknown? false}]
            [:grant/give {:kind :merge}]
            [:landing/queue {:u "u1"} :refused :already-queued]
            [:landing/prepare {:j "j1" :u "u1"}]
            [:landing/prepared {:u "u1" :j "j1"}]
            [:job/ended {:j "j1" :outcome :completed :actions-unknown? false}]
            [:landing/land {:j "j2" :u "u1"}]
            [:landing/landed {:u "u1" :j "j2"} :refused :push-not-admitted]
            [:landing/admit-push {:u "u1" :j "j2"}]
            [:grant/spend {:kind :merge} :refused :push-begun]
            [:landing/landed {:u "u1" :j "j2"}]
            [:landing/upgrade-answered {:w "ws" :commits ["c"] :paid? true}]
            [:landing/upgrade-answered {:w "ws" :commits ["c"] :paid? true} :refused :no-such-landing-owed]]
    :then [[["u1" :unit-of-work/status :merged] ["ws" :workstream/closed? true]]
           [(not [_ :landing/step _]) (not [?g :grant/kind :merge])]
           [[?i :inbox-item/kind :unit-merged] (not [?x :inbox-item/kind ?k] [(not= ?k :unit-merged)])]]})

(def asked
  '{:lexicon/scenario "a change interrupted five times in a row is the person's, and trying it again starts the count over"
    :steps [[:workstream/create {:w "ws" :project :nido :lands :push-main}]
            [:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:session/came-up {:s "u1" :cwd "/w/a"}]
            [:grant/give {:kind :merge}]
            [:landing/prepare {:j "j1" :u "u1"}]
            [:job/ended {:j "j1" :outcome :failed :actions-unknown? false}]
            [:landing/prepare {:j "j2" :u "u1"}]
            [:job/ended {:j "j2" :outcome :completed :actions-unknown? false}]
            [:landing/prepare {:j "j3" :u "u1"}]
            [:landing/interrupted {:u "u1" :j "j3"}]
            [:job/ended {:j "j3" :outcome :completed :actions-unknown? false}]
            [:landing/prepare {:j "j4" :u "u1"}]
            [:job/ended {:j "j4" :outcome :failed :actions-unknown? false}]
            [:landing/prepare {:j "j5" :u "u1"}]
            [:job/ended {:j "j5" :outcome :failed :actions-unknown? false}]
            [:landing/prepare {:j "j6" :u "u1"} :refused :landing-step-does-not-follow]
            [:operator-ask/answer {:a "landing interrupted u1 1" :answer "Try the landing again" :by :person}]]
    :then [[[?l :landing/step :waiting] [?l :landing/interruptions 0]]
           [[?a :operator-ask/kind :landing-interrupted] [?a :operator-ask/status :answered]]
           [[?g :grant/kind :merge]]]})

(def push-unknown
  '{:lexicon/scenario "a change whose push nobody answered is not sent back, by taking the Land back or by the answer, until main was read"
    :steps [[:workstream/create {:w "ws" :project :nido :lands :push-main}]
            [:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:session/came-up {:s "u1" :cwd "/w/a"}]
            [:grant/give {:kind :merge}]
            [:landing/prepare {:j "j1" :u "u1"}]
            [:landing/prepared {:u "u1" :j "j1"}]
            [:job/ended {:j "j1" :outcome :completed :actions-unknown? false}]
            [:landing/land {:j "j2" :u "u1"}]
            [:landing/admit-push {:u "u1" :j "j2"}]
            [:job/ended {:j "j2" :outcome :failed :actions-unknown? false}]
            [:grant/spend {:kind :merge} :refused :push-begun]
            [:unit-of-work/record-merge {:u "u1"} :refused :push-begun]
            [:landing/prepare {:j "j3" :u "u1"}]
            [:job/ended {:j "j3" :outcome :failed :actions-unknown? false}]
            [:landing/prepare {:j "j4" :u "u1"}]
            [:job/ended {:j "j4" :outcome :failed :actions-unknown? false}]
            [:landing/prepare {:j "j5" :u "u1"}]
            [:job/ended {:j "j5" :outcome :failed :actions-unknown? false}]
            [:landing/prepare {:j "j6" :u "u1"}]
            [:job/ended {:j "j6" :outcome :failed :actions-unknown? false}]
            [:operator-ask/answer {:a "landing interrupted u1 1" :answer "no longer" :by :person} :refused :push-begun]
            [:operator-ask/answer {:a "landing interrupted u1 1" :answer "Try the landing again" :by :person}]]
    :then [[[?l :landing/step :waiting] [?l :landing/push-unanswered? true]]
           [["u1" :unit-of-work/status :open]]]})

(def taken
  '{:lexicon/scenario "a push main took owes its upgrade though the landing could not be recorded, and once: recording it later owes nothing paid already"
    :steps [[:workstream/create {:w "ws" :project :nido :lands :push-main}]
            [:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:session/came-up {:s "u1" :cwd "/w/a"}]
            [:grant/give {:kind :merge}]
            [:landing/prepare {:j "j1" :u "u1"}]
            [:landing/prepared {:u "u1" :j "j1"}]
            [:job/ended {:j "j1" :outcome :completed :actions-unknown? false}]
            [:landing/land {:j "j2" :u "u1"}]
            [:landing/push-taken {:u "u1" :j "j2"} :refused :no-such-push]
            [:landing/admit-push {:u "u1" :j "j2"}]
            [:landing/push-taken {:u "u1" :j "j2"}]
            [:landing/interrupted {:u "u1" :j "j2"}]
            [:job/ended {:j "j2" :outcome :completed :actions-unknown? false}]
            [:landing/upgrade-answered {:w "ws" :commits ["c"] :paid? true}]
            [:landing/prepare {:j "j3" :u "u1"}]
            [:landing/push-taken {:u "u1" :j "j3"} :refused :push-already-taken]
            [:landing/landed {:u "u1" :j "j3"}]]
    :then [[["u1" :unit-of-work/status :merged] (not ["ws" :workstream/unpaid-landings _])]]})

(def by-hand
  '{:lexicon/scenario "a landing a person ran is kept where a workstream is recorded, and what main took owes its upgrade"
    :steps [[:landing/refused-by-hand {:w "ws"} :refused :nothing-to-record]
            [:workstream/create {:w "ws" :project :nido :lands :push-main}]
            [:landing/refused-by-hand {:w "ws"}]
            [:landing/landed-by-hand {:w "ws" :commit "c1"}]
            [:landing/upgrade-answered {:w "ws" :commits ["c1"] :paid? false}]]
    :then [[["ws" :workstream/unpaid-landings "c1"] ["ws" :workstream/failed-upgrades "c1"]]]})

(def dismissed
  '{:lexicon/scenario "a dismissal takes a queued change with it, but not one whose push main has yet to answer"
    :steps [[:workstream/create {:w "ws" :project :nido :lands :push-main}]
            [:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:session/came-up {:s "u1" :cwd "/w/a"}]
            [:grant/give {:kind :merge}]
            [:landing/prepare {:j "j1" :u "u1"}]
            [:landing/prepared {:u "u1" :j "j1"}]
            [:job/ended {:j "j1" :outcome :completed :actions-unknown? false}]
            [:landing/land {:j "j2" :u "u1"}]
            [:landing/admit-push {:u "u1" :j "j2"}]
            [:workstream/dismiss {:w "ws"} :refused :push-begun]
            [:landing/push-refused {:u "u1" :j "j2"}]
            [:workstream/dismiss {:w "ws"}]]
    :then [[["ws" :workstream/closed? true] ["u1" :unit-of-work/status :retracted] ["j2" :job/status :cancelled]]
           [(not [_ :landing/step _]) (not [?g :grant/kind :merge])]]})

(def withdrawn
  '{:lexicon/scenario "taking the Land back takes the change out of the queue and cancels its step"
    :steps [[:workstream/create {:w "ws" :project :nido :lands :push-main}]
            [:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:session/came-up {:s "u1" :cwd "/w/a"}]
            [:grant/give {:kind :merge}]
            [:landing/prepare {:j "j1" :u "u1"}]
            [:landing/needs-work {:u "u1" :j "j1"}]
            [:landing/queue {:u "u1"}]
            [:landing/prepare {:j "j2" :u "u1"} :refused :unit-has-active-job]
            [:job/ended {:j "j1" :outcome :completed :actions-unknown? false}]
            [:landing/prepare {:j "j2" :u "u1"}]
            [:grant/spend {:kind :merge}]]
    :then [[(not [_ :landing/step _])] [["j2" :job/status :cancelled]] [["u1" :unit-of-work/status :open]]]})
