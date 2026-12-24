(ns nido.domain.job
  "A job: one piece of agent work. A unit's job runs in its unit's session; the conductor's own job
   (a conductor turn) has no unit and hears the workstream's inbox. A job runs, may stop on a call
   (a question), is resolved and resumed, and ends completed, failed or cancelled.")

(def Call
  "The question a job stopped on: the decision it needs, what it explored, and the options it sees."
  [:map {:lexicon/value true}
   [:call/key {:doc "the job's own name for the call"} :string]
   [:call/question {:doc "the decision, as one question"} :string]
   [:call/explored {:doc "what it looked at before asking"} :string]
   [:call/options {:doc "the branches it sees"} [:vector :string]]])

(def Job
  [:map
   [:job/id :string]
   [:job/unit-of-work {:lexicon/ref :unit-of-work :optional true :doc "its unit; a conductor turn has none"} :string]
   [:job/status {:doc "where it is in its life"
                 :lexicon/lifecycle {:doc "runs, stops on a call, is resolved and resumed, and ends"
                                     :initial #{:running}
                                     :edges {:running #{:asked :completed :failed :cancelled}
                                             :asked #{:resolved :cancelled}
                                             :resolved #{:running :cancelled}}
                                     :terminal #{:completed :failed :cancelled}}}
    [:enum :running :asked :resolved :completed :failed :cancelled]]
   [:job/attempt {:doc "the attempt it is on: 1, and one more each time it is resumed"} :int]
   [:job/landing {:optional true :doc "the step of a queued landing it is, when nido started it for one"} [:enum :prepare :land]]
   [:job/exited {:optional true :doc "the last attempt whose end is recorded"} :int]
   [:job/cwd {:optional true :doc "the working copy it runs in: its session's"} :string]
   [:job/call {:optional true :doc "the question it stopped on, while it waits for the answer"} Call]
   [:job/resolution {:optional true :doc "how its last call was settled"} [:enum :answered :returned :refused]]
   [:job/reply {:optional true :doc "what settled it: the answer, the instructions, or why it was refused"}
    [:or :string :keyword]]])

(def behaviour
  '{:lexicon/behaviour :job
    :lexicon/doc "One piece of agent work: a unit's, in its session, or the conductor's own turn."
    :lexicon/queries
    [{:name job/active :doc "it is running, asked or resolved" :params [?j]
      :where [[?j :job/status ?s] [(contains? #{:running :asked :resolved} ?s)]]}
     {:name job/bound :doc "an open ask binds its call" :params [?j]
      :where [[?a :operator-ask/binds ?j] [?a :operator-ask/status :open]]}
     {:name job/conductor-running :doc "a conductor turn is running" :params []
      :where [[?k :job/status :running] (not [?k :job/unit-of-work _])]}
     {:name job/well-formed :doc "a question on one line of at most 240 characters, ending in '?'" :params [?q]
      :where [[(string? ?q)] (not [(blank? ?q)]) (not [(includes? ?q "\n")]) [(ends-with? ?q "?")]
              [(count ?q) ?n] [(<= ?n 240)]]}]
    :lexicon/requirements
    [{:name job/asked :doc "It stopped on a call." :params [?j] :refusal :job-not-asked :holds [[?j :job/status :asked]]}
     {:name job/resolved :doc "Its call was settled." :params [?j] :refusal :job-not-resolved :holds [[?j :job/status :resolved]]}
     {:name job/a-units :doc "It is a unit's job: the conductor's own call goes to the person." :params [?j]
      :refusal :conductor-ask-goes-to-the-person :holds [[?j :job/unit-of-work _]]}
     {:name job/unbound :doc "No open ask binds its call." :params [?j] :refusal :call-bound-by-operator-ask
      :holds [(not (job/bound ?j))]}
     {:name job/no-conductor-running :doc "No conductor turn is running." :params [] :refusal :conductor-job-running
      :holds [(not (job/conductor-running))]}]
    :lexicon/actions
    [{:name :job/start-in-unit
      :doc "The conductor starts a job in a unit, which runs in the unit's session."
      :by :conductor
      :input [[:j ?j [:mint :job]] [:u ?u [:ref :unit-of-work]] [:instructions ?i [:schema :text]]]
      :where [[?u :unit-of-work/workstream ?w]]
      :requires [(workstream/not-closed ?w) (unit-of-work/startable ?u)]
      :effects [[:create ?j :job {:job/unit-of-work ?u :job/status :running :job/attempt 1}]
                [:for-each [[?u :unit-of-work/session ?s] [?s :session/cwd ?cwd]] [:set ?j :job/cwd ?cwd]]]
      :enacts {:command :start-job :keys {:j :job :u :unit :instructions [:spec :instructions]}}}

     {:name :job/start-conductor-turn
      :doc "Control starts a conductor turn, which hears everything the inbox holds."
      :by :control
      :input [[:j ?j [:mint :job]] [:w ?w [:ref :workstream]]]
      :requires [(workstream/not-closed ?w) (job/no-conductor-running)]
      :effects [[:create ?j :job {:job/status :running :job/attempt 1}]
                [:for-each [[?i :inbox-item/status :unheard]]
                 [:move ?i :inbox-item/status [:unheard :heard]] [:set ?i :inbox-item/heard-by ?j]]]
      :enacts {:command :start-job :keys {:j :job} :const {:unit nil :spec {:instructions "hear the inbox"}}
               :stamp :hears-the-inbox}}

     {:name :job/ended
      :doc "A job reports how its attempt ended."
      :by :job
      :input [[:j ?j [:ref :job]]
              [:outcome ?outcome [:schema [:enum :completed :failed :cancelled]]]
              [:actions-unknown? ?unknown [:schema :boolean]]]
      :where [[?j :job/attempt ?n]]
      :refusal :job-not-running
      :cases [{:case "it was running: it ends as reported"
               :where [[?j :job/status :running]]
               :moves {?j {:job/status [:running ?outcome]}}
               :effects [[:set ?j :job/exited ?n]
                         [:when [[(true? ?unknown)] [?j :job/unit-of-work ?u] [(str "job " ?j " attempt " ?n) ?key]]
                          [:add ?u :unit-of-work/unknowns ?key]]]}
              {:case "it was cancelled and its attempt's end not yet recorded: the end is recorded, and it stays cancelled"
               :where [[?j :job/status :cancelled] (not [?j :job/exited ?n])]
               :effects [[:set ?j :job/exited ?n]]}]
      :enacts {:command :record-outcome :keys {:j :job :outcome :outcome :actions-unknown? :actions-unknown?}}}

     {:name :job/asked
      :doc "A job stops on a call: a question for the conductor, or through it for the person."
      :by :job
      :input [[:j ?j [:ref :job]] [:call ?call [:schema :drawn-call]]]
      :where [[?j :job/attempt ?n] [(get ?call :call/question) ?q]]
      :refusal :job-not-running
      :cases [{:case "it was running and the question is well formed: it waits on the call"
               :where [[?j :job/status :running] (job/well-formed ?q) (not [?w :workstream/closed? true])]
               :moves {?j {:job/status [:running :asked]}}
               :effects [[:set ?j :job/call ?call] [:set ?j :job/exited ?n]]}
              {:case "it was running on a workstream closed since, where nobody answers: it is cancelled"
               :where [[?j :job/status :running] (job/well-formed ?q) [?w :workstream/closed? true]]
               :moves {?j {:job/status [:running :cancelled]}}
               :effects [[:set ?j :job/exited ?n]]}
              {:case "it was running and the question is malformed: it failed, and never reaches anyone"
               :where [[?j :job/status :running] (not (job/well-formed ?q))]
               :moves {?j {:job/status [:running :failed]}}
               :effects [[:set ?j :job/exited ?n]]}
              {:case "it was cancelled and its attempt's end not yet recorded: the end is recorded, and it stays cancelled"
               :where [[?j :job/status :cancelled] (not [?j :job/exited ?n])]
               :effects [[:set ?j :job/exited ?n]]}]
      :enacts {:command :record-outcome :keys {:j :job :call :call} :const {:outcome :asked}}}

     {:name :job/answer-call
      :doc "The conductor answers a unit job's call that no ask has put to the person."
      :by :conductor
      :input [[:j ?j [:ref :job]] [:answer ?x [:schema :text]]]
      :requires [(job/asked ?j) (job/a-units ?j) (job/unbound ?j)]
      :moves {?j {:job/status [:asked :resolved]}}
      :effects [[:retract ?j :job/call] [:set ?j :job/resolution :answered] [:set ?j :job/reply ?x]]
      :enacts {:command :answer-call :keys {:j :job :answer :answer}}}

     {:name :job/return-call
      :doc "The conductor sends a unit job's call back with instructions instead of an answer."
      :by :conductor
      :input [[:j ?j [:ref :job]] [:instructions ?x [:schema :text]]]
      :requires [(job/asked ?j) (job/a-units ?j) (job/unbound ?j)]
      :moves {?j {:job/status [:asked :resolved]}}
      :effects [[:retract ?j :job/call] [:set ?j :job/resolution :returned] [:set ?j :job/reply ?x]]
      :enacts {:command :return-call :keys {:j :job :instructions :instructions}}}

     {:name :job/resume
      :doc "The conductor resumes a job whose call was settled, on its next attempt."
      :by :conductor
      :input [[:j ?j [:ref :job]]]
      :where [[?j :job/attempt ?n] [(inc ?n) ?next]]
      :requires [(job/resolved ?j)]
      :cases [{:case "a unit's job: its unit must be free to run it"
               :where [[?j :job/unit-of-work ?u]]
               :requires [(unit-of-work/not-held ?u) (unit-of-work/free-of-asks ?u) (unit-of-work/no-unknowns ?u)
                          (unit-of-work/session-ready ?u)]}
              {:case "the conductor's own: no other conductor turn may be running"
               :where [(not [?j :job/unit-of-work _])]
               :requires [(job/no-conductor-running)]}]
      :moves {?j {:job/status [:resolved :running]}}
      :effects [[:set ?j :job/attempt ?next]]
      :enacts {:command :resume-job :keys {:j :job}}}]

    :lexicon/consequences
    [{:name :job/a-units-end-is-heard
      :doc "The conductor hears every end of a unit's job: completed, failed, or cancelled by a hold or an ask."
      :when [:becomes ?j :job/status #{:completed :failed :cancelled}]
      :where [[?j :job/unit-of-work ?u]]
      :then [[:create _ :inbox-item {:inbox-item/kind :job-ended :inbox-item/unit ?u :inbox-item/job ?j
                                     :inbox-item/status :unheard}]]}
     {:name :job/a-units-call-is-heard
      :doc "The conductor hears that a unit's job stopped on a call."
      :when [:becomes ?j :job/status :asked]
      :where [[?j :job/unit-of-work ?u]]
      :then [[:create _ :inbox-item {:inbox-item/kind :job-asked :inbox-item/unit ?u :inbox-item/job ?j
                                     :inbox-item/status :unheard}]]}
     {:name :job/a-completed-turn-disposes-what-it-heard
      :doc "A conductor turn that completes has dealt with what it heard."
      :when [:becomes ?j :job/status :completed]
      :where [(not [?j :job/unit-of-work _]) [?i :inbox-item/heard-by ?j]]
      :then [[:delete ?i :inbox-item]]}
     {:name :job/a-failed-turn-hears-again
      :doc "What a conductor turn heard goes back in the inbox when the turn fails: the next turn hears it again."
      :when [:becomes ?j :job/status #{:failed :cancelled}]
      :where [(not [?j :job/unit-of-work _]) [?i :inbox-item/heard-by ?j]]
      :moves {?i {:inbox-item/status [:heard :unheard]}}
      :then [[:retract ?i :inbox-item/heard-by]]}]

    :lexicon/obligations
    [{:name :job/owes-settling-a-units-call
      :doc "The conductor owes every unit's call no ask binds an answer, a return, or an ask to the person."
      :actor :conductor
      :whenever [[?j :job/status :asked] [?j :job/unit-of-work _] (not (job/bound ?j))]
      :owes [[:job/answer-call {:j ?j}] [:job/return-call {:j ?j}] [:operator-ask/raise {:js #{?j}}]]}
     {:name :job/owes-resuming
      :doc "The conductor owes resuming every job whose call was settled."
      :actor :conductor
      :whenever [[?j :job/status :resolved]]
      :owes [[:job/resume {:j ?j}]]}]

    :lexicon/invariants
    [{:name :job/call-iff-asked :system :ask-without-asked-job
      :doc "A job holds a call exactly while it is asked."
      :about [?j :job]
      :violation [(or (and [?j :job/status :asked] [(missing? ?j :job/call)])
                      (and [?j :job/call _] (not [?j :job/status :asked])))]}
     {:name :job/one-conductor-turn :system :conductor-has-two-running-jobs
      :doc "At most one conductor turn runs."
      :about [?j :job]
      :violation [[?j :job/status :running] (not [?j :job/unit-of-work _])
                  [?k :job/status :running] (not [?k :job/unit-of-work _]) [(not= ?j ?k)]]}
     {:name :job/runs-in-its-units-session :system :unit-job-outside-its-session
      :doc "A running unit job runs in its unit's ready session, at its working copy."
      :about [?j :job]
      :violation [[?j :job/status :running] [?j :job/unit-of-work ?u]
                  (or (not (unit-of-work/session-ready ?u))
                      (and [?u :unit-of-work/session ?s] [?s :session/cwd ?c] (not [?j :job/cwd ?c])))]}]})

(def scenario
  '{:lexicon/scenario "a unit's job stops on a call, the conductor answers it, and it runs on"
    :steps [[:unit-of-work/open {:w "ws" :u "u1" :project "p1" :goal "go"}]
            [:session/came-up {:s "u1" :cwd "/w/a"}]
            [:job/start-in-unit {:j "j1" :u "u1" :instructions "go"}]
            [:job/asked {:j "j1" :call {:call/key "c1" :call/question "Which way?" :call/explored "looked" :call/options ["go"]}}]
            [:job/answer-call {:j "j1" :answer "left"}]
            [:job/resume {:j "j1"}]]
    :then [[["j1" :job/status :running]] [["j1" :job/attempt 2]] [["j1" :job/resolution :answered]] [["j1" :job/reply "left"]]]})
