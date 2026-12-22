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
    [:enum false true]]])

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
     {:name workstream/units-over :doc "None of its units is still open." :params [?w]
      :refusal :units-not-landed
      :holds [(not [?u :unit-of-work/workstream ?w] [?u :unit-of-work/status :open])]}
     {:name workstream/no-work-in-flight :doc "None of its units is open and none of its jobs is active." :params [?w]
      :refusal :work-in-flight
      :holds [(not [?u :unit-of-work/workstream ?w] [?u :unit-of-work/status :open])
              (not [?j :job/id _] (job/active ?j))]}]
    :lexicon/actions
    [{:name :workstream/create
      :doc "The person records a workstream for a project."
      :by :person
      :input [[:w ?w [:ref :workstream]] [:project ?p [:schema [:enum :nido :fukan]]]]
      :requires [(workstream/unrecorded ?w)]
      :moves {?w {:workstream/recorded? [false true]}}
      :enacts {:command :create-workstream :keys {:project [:identity :project]} :const {:identity {:created-at "t"}}}}

     {:name :workstream/discard
      :doc "Control discards a workstream minted for work that never started: no unit of it is open and no job of it active."
      :by :control
      :input [[:w ?w [:ref :workstream]]]
      :requires [(workstream/recorded ?w) (workstream/no-work-in-flight ?w)]
      :moves {?w {:workstream/discarded? [false true]}}
      :enacts {:command :discard-workstream}}

     {:name :workstream/close
      :doc "The conductor closes the workstream once every unit has merged or been retracted; its watches end with it, every open ask is withdrawn, and every job waiting on an answer or to resume is cancelled."
      :by :conductor
      :input [[:w ?w [:ref :workstream]]]
      :requires [(workstream/not-closed ?w) (workstream/units-over ?w)]
      :moves {?w {:workstream/closed? [false true]}}
      :effects [[:for-each [[?x :watch/id _]] [:delete ?x :watch]]
                [:for-each [[?j :job/status :asked]] [:move ?j :job/status [:asked :cancelled]] [:retract ?j :job/call]]
                [:for-each [[?k :job/status :resolved]] [:move ?k :job/status [:resolved :cancelled]]]
                [:for-each [[?a :operator-ask/status :open]] [:move ?a :operator-ask/status [:open :withdrawn]]]]
      :enacts {:command :close-workstream}}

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
    :steps [[:workstream/create {:w "ws" :project :nido}]
            [:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:workstream/close {:w "ws"} :refused :units-not-landed]
            [:unit-of-work/retract {:u "u1"}]
            [:workstream/close {:w "ws"}]
            [:unit-of-work/open {:w "ws" :u "u2" :project "p1" :goal "go"} :refused :workstream-closed]]
    :then [[["ws" :workstream/closed? true]] [["u1" :unit-of-work/status :retracted]]]})

(def reopened
  '{:lexicon/scenario "a closed workstream is reopened, and work starts in it again"
    :steps [[:workstream/create {:w "ws" :project :nido}]
            [:workstream/reopen {:w "ws"} :refused :workstream-not-closed]
            [:workstream/close {:w "ws"}]
            [:workstream/reopen {:w "ws"}]
            [:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]]
    :then [[["ws" :workstream/closed? false]] [["u1" :unit-of-work/status :open]]]})

(def discarded
  '{:lexicon/scenario "a workstream with work in flight is not discarded, and a discarded one is not recorded again"
    :steps [[:workstream/create {:w "ws" :project :nido}]
            [:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:workstream/discard {:w "ws"} :refused :work-in-flight]
            [:unit-of-work/retract {:u "u1"}]
            [:workstream/discard {:w "ws"}]
            [:workstream/discard {:w "ws"} :refused :no-such-workstream]
            [:workstream/create {:w "ws" :project :nido} :refused :workstream-exists]]
    :then [[["ws" :workstream/discarded? true]]]})
