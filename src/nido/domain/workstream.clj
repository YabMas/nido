(ns nido.domain.workstream
  "A workstream: where a person's work is held, recorded once and closed once every unit of it is
   over. One minted for work that never started is discarded instead of kept.")

(def Workstream
  [:map
   [:workstream/id :string]
   [:workstream/recorded? {:doc "its identity was recorded"
                           :lexicon/lifecycle {:doc "recorded once" :initial #{false} :edges {false #{true}} :terminal #{true}}}
    [:enum false true]]
   [:workstream/discarded? {:doc "it was minted for work that never started, and discarded: it is no workstream any more"
                            :lexicon/lifecycle {:doc "discarded once" :initial #{false} :edges {false #{true}} :terminal #{true}}}
    [:enum false true]]
   [:workstream/closed? {:doc "it was closed; nothing starts in it again until it is reopened"
                         :lexicon/lifecycle {:doc "closed, and reopened when later work arrives for it"
                                             :initial #{false} :edges {false #{true} true #{false}}}}
    [:enum false true]]
   [:workstream/lands-by {:optional true :doc "how its changes reach main: by nido pushing them, or by pull request"}
    [:enum :push-main :pr-squash]]
   [:workstream/units-opened {:doc "how many units were opened in it"} :int]
   [:workstream/unpaid-landings {:optional true :doc "the commits landed from it that the services have not been upgraded onto"}
    [:set :string]]
   [:workstream/failed-upgrades {:optional true :doc "those of them an upgrade onto which failed"} [:set :string]]])

(def behaviour
  '{:lexicon/behaviour :workstream
    :lexicon/doc "The stream a person's work is held in: its units, jobs, asks, grants, watches and inbox."
    :lexicon/requirements
    [{:name workstream/unrecorded :doc "Its identity is not yet recorded (a discarded one was)." :params [?w]
      :refusal :workstream-exists
      :holds [[?w :workstream/recorded? false]]}
     {:name workstream/recorded :doc "Its identity is recorded, and it was not discarded." :params [?w]
      :refusal :no-such-workstream
      :holds [[?w :workstream/recorded? true] [?w :workstream/discarded? false]]}
     {:name workstream/not-closed :doc "It is not closed." :params [?w]
      :refusal :workstream-closed :holds [[?w :workstream/closed? false]]}
     {:name workstream/closed :doc "It is closed." :params [?w]
      :refusal :workstream-not-closed :holds [[?w :workstream/closed? true]]}
     {:name workstream/pushes-main :doc "Its changes land by nido pushing main." :params [?w]
      :refusal :landing-does-not-push-main :holds [[?w :workstream/lands-by :push-main]]}
     {:name workstream/units-over :doc "None of its units is still open." :params [?w]
      :refusal :units-not-landed
      :holds [(not [?u :unit-of-work/workstream ?w] [?u :unit-of-work/status :open])]}
     {:name workstream/no-work-in-flight :doc "None of its units is open and none of its jobs is active." :params [?w]
      :refusal :work-in-flight
      :holds [(not [?u :unit-of-work/workstream ?w] [?u :unit-of-work/status :open])
              (not [?j :job/id _] (job/active ?j))]}
     {:name workstream/something-to-give-up :doc "It is open, or a job of it is still active." :params [?w]
      :refusal :workstream-closed
      :holds [(or-join [?w] [?w :workstream/closed? false] (and [?j :job/id _] (job/active ?j)))]}]
    :lexicon/actions
    [{:name :workstream/create
      :doc "The person records a workstream for a project."
      :by :person
      :input [[:w ?w [:ref :workstream]] [:project ?p [:schema [:enum :nido :fukan]]]
              [:lands ?lands [:schema [:enum :push-main :pr-squash]]]]
      :requires [(workstream/unrecorded ?w)]
      :moves {?w {:workstream/recorded? [false true]}}
      :effects [[:set ?w :workstream/lands-by ?lands]]
      :enacts {:command :create-workstream :keys {:project [:identity :project] :lands [:binding :landing]}
               :const {:identity {:created-at "t"} :binding {:qa nil}}}}

     {:name :workstream/discard
      :doc "Control discards a workstream minted for work that never started: no unit of it is open and no job of it active."
      :by :control
      :input [[:w ?w [:ref :workstream]]]
      :requires [(workstream/recorded ?w) (workstream/no-work-in-flight ?w)]
      :moves {?w {:workstream/discarded? [false true]}}
      :enacts {:command :discard-workstream}}

     {:name :workstream/close
      :doc "The conductor closes the workstream once every unit has merged or been retracted; its watches end with it, every open ask is withdrawn, and every job waiting on an answer or to resume is cancelled. That the core may close it between phases, which keeps such a job and its session until it ends, is not declared."
      :by :conductor
      :input [[:w ?w [:ref :workstream]]]
      :requires [(workstream/not-closed ?w) (workstream/units-over ?w)]
      :moves {?w {:workstream/closed? [false true]}}
      :effects [[:for-each [[?x :watch/id _]] [:delete ?x :watch]]
                [:for-each [[?j :job/status :asked]] [:move ?j :job/status [:asked :cancelled]] [:retract ?j :job/call]]
                [:for-each [[?k :job/status :resolved]] [:move ?k :job/status [:resolved :cancelled]]]
                [:for-each [[?a :operator-ask/status :open]] [:move ?a :operator-ask/status [:open :withdrawn]]]]
      :enacts {:command :close-workstream}}

     {:name :workstream/dismiss
      :doc "The person gives the work up: every job still active is cancelled, every open unit's goal retracted and every open ask withdrawn, on a workstream closed already as on an open one, which is closed with it. Refused while main has yet to answer a push of its queued change. That it also quiets what the conductor had not heard is not declared: an inbox item here carries no mark of it."
      :by :person
      :input [[:w ?w [:ref :workstream]]]
      :requires [(workstream/something-to-give-up ?w) (landing/grant-not-being-pushed :merge)]
      :cases [{:case "it is open: it closes, and what is under way stops"
               :where [[?w :workstream/closed? false]]
               :moves {?w {:workstream/closed? [false true]}}
               :effects [[:for-each [[?x :watch/id _]] [:delete ?x :watch]]
                         [:for-each [[?r :job/status :running]] [:move ?r :job/status [:running :cancelled]]]
                         [:for-each [[?j :job/status :asked]] [:move ?j :job/status [:asked :cancelled]] [:retract ?j :job/call]]
                         [:for-each [[?k :job/status :resolved]] [:move ?k :job/status [:resolved :cancelled]]]
                         [:for-each [[?a :operator-ask/status :open]] [:move ?a :operator-ask/status [:open :withdrawn]]]
                         [:for-each [[?u :unit-of-work/status :open]] [:move ?u :unit-of-work/status [:open :retracted]]]]}
              {:case "it is closed and a job of it still runs: the job is cancelled"
               :where [[?w :workstream/closed? true]]
               :effects [[:for-each [[?r :job/status :running]] [:move ?r :job/status [:running :cancelled]]]]}]
      :enacts {:command :close-workstream :const {:stop? true}}}

     {:name :workstream/reopen
      :doc "Control reopens a closed workstream when work arrives for it again: a later fire on its ref, or a findings round filed on it."
      :by :control
      :input [[:w ?w [:ref :workstream]]]
      :requires [(workstream/closed ?w)]
      :moves {?w {:workstream/closed? [true false]}}
      :enacts {:command :reopen-workstream}}]
    :lexicon/invariants
    [{:name :workstream/closed-holds-no-open-unit :system :closed-with-open-unit
      :doc "A closed workstream holds no open unit."
      :about [?w :workstream]
      :violation [[?w :workstream/closed? true] [?u :unit-of-work/workstream ?w] [?u :unit-of-work/status :open]]}
     {:name :workstream/closed-holds-no-watch :system :closed-with-open-watch
      :doc "A closed workstream holds no watch: its conductor is woken by nothing."
      :about [?w :workstream]
      :violation [[?w :workstream/closed? true] [?x :watch/id _]]}]})

(def scenario
  '{:lexicon/scenario "a workstream is closed once its units are over"
    :steps [[:workstream/create {:w "ws" :project :nido :lands :pr-squash}]
            [:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:workstream/close {:w "ws"} :refused :units-not-landed]
            [:unit-of-work/retract {:u "u1"}]
            [:workstream/close {:w "ws"}]
            [:unit-of-work/open {:w "ws" :u "u2" :project "p1" :goal "go"} :refused :workstream-closed]]
    :then [[["ws" :workstream/closed? true]] [["u1" :unit-of-work/status :retracted]]]})

(def dismissed
  '{:lexicon/scenario "a dismissal stops what still runs, on a workstream closed already too"
    :steps [[:workstream/create {:w "ws" :project :nido :lands :pr-squash}]
            [:job/start-conductor-turn {:j "k1" :w "ws"}]
            [:workstream/close {:w "ws"}]
            [:workstream/dismiss {:w "ws"}]
            [:workstream/dismiss {:w "ws"} :refused :workstream-closed]
            [:workstream/reopen {:w "ws"}]
            [:job/start-conductor-turn {:j "k2" :w "ws"}]
            [:workstream/dismiss {:w "ws"}]]
    :then [[["ws" :workstream/closed? true]] [["k1" :job/status :cancelled]] [["k2" :job/status :cancelled]]]})

(def reopened
  '{:lexicon/scenario "a closed workstream is reopened, and work starts in it again"
    :steps [[:workstream/create {:w "ws" :project :nido :lands :pr-squash}]
            [:workstream/reopen {:w "ws"} :refused :workstream-not-closed]
            [:workstream/close {:w "ws"}]
            [:workstream/reopen {:w "ws"}]
            [:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]]
    :then [[["ws" :workstream/closed? false]] [["u1" :unit-of-work/status :open]]]})

(def discarded
  '{:lexicon/scenario "a workstream with work in flight is not discarded, and a discarded one is not recorded again"
    :steps [[:workstream/create {:w "ws" :project :nido :lands :pr-squash}]
            [:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:workstream/discard {:w "ws"} :refused :work-in-flight]
            [:unit-of-work/retract {:u "u1"}]
            [:workstream/discard {:w "ws"}]
            [:workstream/discard {:w "ws"} :refused :no-such-workstream]
            [:workstream/create {:w "ws" :project :nido :lands :pr-squash} :refused :workstream-exists]]
    :then [[["ws" :workstream/discarded? true]]]})
